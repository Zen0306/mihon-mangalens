package eu.kanade.tachiyomi.ui.reader.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import eu.kanade.tachiyomi.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Flood-fill speech-bubble locator, pixel-accurate bubble cleaner, directional distance-weighted
 * artwork inpainter, and oval/emotion-aware balanced comic typesetter running inside Mihon's reader.
 */
object ReaderBubbleRedrawer {

    enum class BubbleShape {
        OVAL,
        RECTANGLE,
        OPEN_BUBBLE,
        ARTWORK,
    }

    private enum class TextTone {
        NORMAL,
        SHOUT,
        THOUGHT,
    }

    data class LocatedBubble(
        val ocrRect: Rect,
        val bubbleBounds: Rect,
        val safeTextRect: Rect,
        val shape: BubbleShape,
        val fillColor: Int,
        val textColor: Int,
        val isDarkBubble: Boolean,
        val translatedText: String,
        val rowLeftFrac: FloatArray? = null,
        val rowRightFrac: FloatArray? = null,
    ) {
        val isEnclosedBubble: Boolean get() = shape == BubbleShape.OVAL || shape == BubbleShape.RECTANGLE
        val usesCleanPaperFill: Boolean get() = shape != BubbleShape.ARTWORK
    }

    fun redrawPage(
        context: Context,
        rawBitmap: Bitmap,
        bubbles: List<ReaderMergedBubble>,
        translations: List<String>,
        config: ReaderTranslateConfig,
    ): Bitmap {
        val located = bubbles.mapIndexedNotNull { idx, b ->
            val translated = translations.getOrNull(idx)?.trim().orEmpty()
            if (translated.isEmpty()) return@mapIndexedNotNull null
            val item = locateBubble(rawBitmap, Rect(b.left, b.top, b.right, b.bottom), translated)
            // Skip tiny isolated 1-char non-bubble artwork glitches (stray lines/digits on clothes or walls)
            if (item.shape == BubbleShape.ARTWORK &&
                b.text.length == 1 &&
                translated.length <= 2 &&
                !translated.contains('!') &&
                !translated.contains('?')
            ) {
                return@mapIndexedNotNull null
            }
            item
        }
        if (located.isEmpty()) return rawBitmap.copy(Bitmap.Config.ARGB_8888, false)

        val output = rawBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val w = output.width
        val h = output.height
        val pixels = IntArray(w * h)
        output.getPixels(pixels, 0, w, 0, 0, w, h)

        for (item in located) {
            when (item.shape) {
                BubbleShape.OVAL, BubbleShape.RECTANGLE -> cleanEnclosedBubble(pixels, w, h, item)
                BubbleShape.OPEN_BUBBLE -> cleanOpenBubble(pixels, w, h, item)
                BubbleShape.ARTWORK -> inpaintArtworkText(pixels, w, h, item)
            }
        }
        output.setPixels(pixels, 0, w, 0, 0, w, h)

        val canvas = Canvas(output)
        val typeface = resolveTypeface(context, config.fontStyle)
        val scale = (config.fontScalePercent.coerceIn(70, 150)) / 100f
        val placedArtworkRects = ArrayList<Rect>()

        for (item in located) {
            typesetBubble(canvas, w, h, item, typeface, config.allCaps, scale, placedArtworkRects)
        }

        return output
    }

    private fun resolveTypeface(context: Context, style: TranslateFontStyle): Typeface = when (style) {
        TranslateFontStyle.BALSAMIQ ->
            ResourcesCompat.getFont(context, R.font.manga_comic) ?: Typeface.DEFAULT_BOLD
        TranslateFontStyle.COMIC_NEUE ->
            ResourcesCompat.getFont(context, R.font.manga_comic_neue) ?: Typeface.DEFAULT_BOLD
        TranslateFontStyle.CLEAN_SANS ->
            Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun locateBubble(bitmap: Bitmap, ocrRect: Rect, translatedText: String): LocatedBubble {
        val bw = bitmap.width
        val bh = bitmap.height
        val clamped = Rect(
            ocrRect.left.coerceIn(0, bw - 1),
            ocrRect.top.coerceIn(0, bh - 1),
            ocrRect.right.coerceIn(1, bw),
            ocrRect.bottom.coerceIn(1, bh),
        )
        val bg = sampleDominantBg(bitmap, clamped)
        val isLight = bg.luma >= 188
        val isDark = bg.luma <= 68
        val uniform = bg.spread <= 34

        if (!uniform || (!isLight && !isDark)) {
            val dark = bg.luma < 120
            return LocatedBubble(
                ocrRect = clamped,
                bubbleBounds = clamped,
                safeTextRect = clamped,
                shape = BubbleShape.ARTWORK,
                fillColor = if (dark) Color.rgb(22, 23, 28) else Color.rgb(252, 252, 250),
                textColor = if (dark) Color.rgb(245, 246, 250) else Color.rgb(18, 18, 22),
                isDarkBubble = dark,
                translatedText = translatedText,
            )
        }

        val expandX = min((bw * 0.24f).toInt(), max(clamped.width(), 120))
        val expandY = min((bh * 0.20f).toInt(), max(clamped.height(), 120))
        val roi = Rect(
            (clamped.left - expandX).coerceAtLeast(0),
            (clamped.top - expandY).coerceAtLeast(0),
            (clamped.right + expandX).coerceAtMost(bw),
            (clamped.bottom + expandY).coerceAtMost(bh),
        )
        val step = if (max(roi.width(), roi.height()) > 420) 2 else 1
        val gw = max(1, roi.width() / step)
        val gh = max(1, roi.height() / step)
        val total = gw * gh

        val roiW = roi.width()
        val roiH = roi.height()
        val roiPx = IntArray(roiW * roiH)
        bitmap.getPixels(roiPx, 0, roiW, roi.left, roi.top, roiW, roiH)

        val bgR = Color.red(bg.color)
        val bgG = Color.green(bg.color)
        val bgB = Color.blue(bg.color)

        fun matches(gx: Int, gy: Int): Boolean {
            val c = roiPx[min(roiH - 1, gy * step) * roiW + min(roiW - 1, gx * step)]
            return abs(Color.red(c) - bgR) <= 44 &&
                abs(Color.green(c) - bgG) <= 44 &&
                abs(Color.blue(c) - bgB) <= 44
        }

        val visited = BooleanArray(total)
        val queue = IntArray(total)
        var head = 0
        var tail = 0

        fun enqueue(gx: Int, gy: Int) {
            val idx = gy * gw + gx
            if (!visited[idx] && matches(gx, gy)) {
                visited[idx] = true
                queue[tail++] = idx
            }
        }

        val sL = ((clamped.left - roi.left) / step).coerceIn(0, gw - 1)
        val sT = ((clamped.top - roi.top) / step).coerceIn(0, gh - 1)
        val sR = ((clamped.right - roi.left) / step).coerceIn(sL, gw - 1)
        val sB = ((clamped.bottom - roi.top) / step).coerceIn(sT, gh - 1)
        for (gx in sL..sR) {
            enqueue(gx, sT)
            enqueue(gx, sB)
            enqueue(gx, (sT + sB) / 2)
        }
        for (gy in sT..sB) {
            enqueue(sL, gy)
            enqueue(sR, gy)
            enqueue((sL + sR) / 2, gy)
        }

        var minGx = gw
        var minGy = gh
        var maxGx = 0
        var maxGy = 0
        var touchL = false
        var touchR = false
        var touchT = false
        var touchB = false

        while (head < tail) {
            val idx = queue[head++]
            val gx = idx % gw
            val gy = idx / gw
            if (gx < minGx) minGx = gx
            if (gx > maxGx) maxGx = gx
            if (gy < minGy) minGy = gy
            if (gy > maxGy) maxGy = gy
            if (gx == 0) touchL = true
            if (gx == gw - 1) touchR = true
            if (gy == 0) touchT = true
            if (gy == gh - 1) touchB = true

            if (gx > 0) enqueue(gx - 1, gy)
            if (gx + 1 < gw) enqueue(gx + 1, gy)
            if (gy > 0) enqueue(gx, gy - 1)
            if (gy + 1 < gh) enqueue(gx, gy + 1)
        }

        val edges = (if (touchL) 1 else 0) + (if (touchR) 1 else 0) + (if (touchT) 1 else 0) + (if (touchB) 1 else 0)
        val fillRatio = tail.toFloat() / total.coerceAtLeast(1)
        val escaped = tail == 0 || edges >= 3 || fillRatio > 0.72f || maxGx <= minGx || maxGy <= minGy

        if (escaped) {
            val isOpenBubble = borderRingMatchesBg(bitmap, clamped, bg.color) >= 0.78f
            val openSafe = if (isOpenBubble) {
                val padX = max(8, (clamped.width() * 0.14f).toInt())
                val padY = max(6, (clamped.height() * 0.10f).toInt())
                Rect(
                    (clamped.left - padX).coerceAtLeast(4),
                    (clamped.top - padY).coerceAtLeast(4),
                    (clamped.right + padX).coerceAtMost(bw - 4),
                    (clamped.bottom + padY).coerceAtMost(bh - 4),
                )
            } else {
                clamped
            }
            return LocatedBubble(
                ocrRect = clamped,
                bubbleBounds = openSafe,
                safeTextRect = openSafe,
                shape = if (isOpenBubble) BubbleShape.OPEN_BUBBLE else BubbleShape.ARTWORK,
                fillColor = bg.color,
                textColor = if (isDark) Color.rgb(245, 246, 250) else Color.rgb(18, 18, 22),
                isDarkBubble = isDark,
                translatedText = translatedText,
            )
        }

        val bounds = Rect(
            (roi.left + minGx * step).coerceIn(0, bw - 1),
            (roi.top + minGy * step).coerceIn(0, bh - 1),
            (roi.left + (maxGx + 1) * step).coerceIn(1, bw),
            (roi.top + (maxGy + 1) * step).coerceIn(1, bh),
        )
        val contour = analyzeBubbleContour(visited, gw, minGx, minGy, maxGx, maxGy, roi, step, clamped)

        return LocatedBubble(
            ocrRect = clamped,
            bubbleBounds = bounds,
            safeTextRect = contour.safeRect,
            shape = contour.shape,
            fillColor = bg.color,
            textColor = if (isDark) Color.rgb(245, 246, 250) else Color.rgb(18, 18, 22),
            isDarkBubble = isDark,
            translatedText = translatedText,
            rowLeftFrac = contour.leftFrac,
            rowRightFrac = contour.rightFrac,
        )
    }

    private data class ContourAnalysis(
        val safeRect: Rect,
        val shape: BubbleShape,
        val leftFrac: FloatArray?,
        val rightFrac: FloatArray?,
    )

    private fun analyzeBubbleContour(
        visited: BooleanArray,
        gw: Int,
        minGx: Int,
        minGy: Int,
        maxGx: Int,
        maxGy: Int,
        roi: Rect,
        step: Int,
        fallback: Rect,
    ): ContourAnalysis {
        val spanW = maxGx - minGx + 1
        val spanH = maxGy - minGy + 1
        if (spanW < 6 || spanH < 6) {
            return ContourAnalysis(fallback, BubbleShape.RECTANGLE, null, null)
        }

        // Sample 16 horizontal bands across the bubble height for shape classification & oval indents
        val bands = 16
        val leftFrac = FloatArray(bands)
        val rightFrac = FloatArray(bands)
        val bandWidths = FloatArray(bands)

        for (b in 0 until bands) {
            val yFrac = (b + 0.5f) / bands
            val gy = (minGy + (yFrac * (spanH - 1)).roundToInt()).coerceIn(minGy, maxGy)
            var rl = -1
            var rr = -1
            val rowBase = gy * gw
            for (gx in minGx..maxGx) {
                if (visited[rowBase + gx]) {
                    if (rl == -1) rl = gx
                    rr = gx
                }
            }
            if (rl != -1 && rr > rl) {
                leftFrac[b] = ((rl - minGx).toFloat() / spanW).coerceIn(0f, 0.42f)
                rightFrac[b] = ((maxGx - rr).toFloat() / spanW).coerceIn(0f, 0.42f)
                bandWidths[b] = (rr - rl + 1).toFloat() / spanW
            } else {
                leftFrac[b] = 0.2f
                rightFrac[b] = 0.2f
                bandWidths[b] = 0.6f
            }
        }

        // Rectangular narration boxes have nearly constant width near the top, middle, and bottom
        val topW = (bandWidths[1] + bandWidths[2]) / 2f
        val midW = (bandWidths[7] + bandWidths[8]) / 2f
        val botW = (bandWidths[13] + bandWidths[14]) / 2f
        val isRectangularBox = midW > 0.7f && min(topW, botW) / midW.coerceAtLeast(0.01f) >= 0.88f

        var inL = minGx
        var inR = maxGx
        for (gy in (minGy + (spanH * 0.22f).toInt())..(maxGy - (spanH * 0.22f).toInt())) {
            var rl = -1
            var rr = -1
            for (gx in minGx..maxGx) {
                if (visited[gy * gw + gx]) {
                    if (rl == -1) rl = gx
                    rr = gx
                }
            }
            if (rl != -1 && rr > rl) {
                inL = max(inL, rl)
                inR = min(inR, rr)
            }
        }

        var inT = minGy
        var inB = maxGy
        for (gx in (minGx + (spanW * 0.25f).toInt())..(maxGx - (spanW * 0.25f).toInt())) {
            var ct = -1
            var cb = -1
            for (gy in minGy..maxGy) {
                if (visited[gy * gw + gx]) {
                    if (ct == -1) ct = gy
                    cb = gy
                }
            }
            if (ct != -1 && cb > ct) {
                inT = max(inT, ct)
                inB = min(inB, cb)
            }
        }

        if (inR - inL < spanW * 0.35f) {
            inL = minGx + (spanW * 0.10f).toInt()
            inR = maxGx - (spanW * 0.10f).toInt()
        }
        if (inB - inT < spanH * 0.35f) {
            inT = minGy + (spanH * 0.10f).toInt()
            inB = maxGy - (spanH * 0.10f).toInt()
        }

        // For oval bubbles we use the wider middle-chord box and let StaticLayout.setIndents tuck top/bottom lines
        val padX = max(3, ((inR - inL) * step * (if (isRectangularBox) 0.05f else 0.04f)).toInt())
        val padY = max(3, ((inB - inT) * step * 0.05f).toInt())
        val cand = if (isRectangularBox) {
            Rect(
                roi.left + inL * step + padX,
                roi.top + inT * step + padY,
                roi.left + (inR + 1) * step - padX,
                roi.top + (inB + 1) * step - padY,
            )
        } else {
            val ovalPadX = max(4, (spanW * step * 0.06f).toInt())
            val ovalPadY = max(4, (spanH * step * 0.07f).toInt())
            Rect(
                roi.left + minGx * step + ovalPadX,
                roi.top + minGy * step + ovalPadY,
                roi.left + (maxGx + 1) * step - ovalPadX,
                roi.top + (maxGy + 1) * step - ovalPadY,
            )
        }

        val valid = cand.width() >= max(24, (fallback.width() * 0.65f).toInt()) &&
            cand.height() >= max(20, (fallback.height() * 0.55f).toInt())
        val safe = if (valid) cand else fallback

        return ContourAnalysis(
            safeRect = safe,
            shape = if (isRectangularBox) BubbleShape.RECTANGLE else BubbleShape.OVAL,
            leftFrac = if (isRectangularBox || !valid) null else leftFrac,
            rightFrac = if (isRectangularBox || !valid) null else rightFrac,
        )
    }

    private fun cleanEnclosedBubble(pixels: IntArray, imgW: Int, imgH: Int, item: LocatedBubble) {
        val roi = Rect(
            (item.bubbleBounds.left - 4).coerceAtLeast(0),
            (item.bubbleBounds.top - 4).coerceAtLeast(0),
            (item.bubbleBounds.right + 4).coerceAtMost(imgW),
            (item.bubbleBounds.bottom + 4).coerceAtMost(imgH),
        )
        val rw = roi.width()
        val rh = roi.height()
        if (rw < 4 || rh < 4) return

        val bgR = Color.red(item.fillColor)
        val bgG = Color.green(item.fillColor)
        val bgB = Color.blue(item.fillColor)

        fun isBg(rx: Int, ry: Int): Boolean {
            val c = pixels[(roi.top + ry) * imgW + (roi.left + rx)]
            return abs(Color.red(c) - bgR) <= 46 &&
                abs(Color.green(c) - bgG) <= 46 &&
                abs(Color.blue(c) - bgB) <= 46
        }

        val mask = BooleanArray(rw * rh)
        val queue = IntArray(rw * rh)
        var head = 0
        var tail = 0

        val oL = (item.ocrRect.left - roi.left).coerceIn(0, rw - 1)
        val oT = (item.ocrRect.top - roi.top).coerceIn(0, rh - 1)
        val oR = (item.ocrRect.right - roi.left).coerceIn(oL, rw - 1)
        val oB = (item.ocrRect.bottom - roi.top).coerceIn(oT, rh - 1)

        fun enqueue(rx: Int, ry: Int) {
            val idx = ry * rw + rx
            if (!mask[idx] && isBg(rx, ry)) {
                mask[idx] = true
                queue[tail++] = idx
            }
        }

        for (rx in oL..oR) {
            enqueue(rx, oT)
            enqueue(rx, oB)
        }
        for (ry in oT..oB) {
            enqueue(oL, ry)
            enqueue(oR, ry)
        }
        while (head < tail) {
            val idx = queue[head++]
            val rx = idx % rw
            val ry = idx / rw
            if (rx > 0) enqueue(rx - 1, ry)
            if (rx + 1 < rw) enqueue(rx + 1, ry)
            if (ry > 0) enqueue(rx, ry - 1)
            if (ry + 1 < rh) enqueue(rx, ry + 1)
        }

        val rowMinX = IntArray(rh) { rw }
        val rowMaxX = IntArray(rh) { -1 }
        val colMinY = IntArray(rw) { rh }
        val colMaxY = IntArray(rw) { -1 }
        for (ry in 0 until rh) {
            val base = ry * rw
            for (rx in 0 until rw) {
                if (mask[base + rx]) {
                    if (rx < rowMinX[ry]) rowMinX[ry] = rx
                    if (rx > rowMaxX[ry]) rowMaxX[ry] = rx
                    if (ry < colMinY[rx]) colMinY[rx] = ry
                    if (ry > colMaxY[rx]) colMaxY[rx] = ry
                }
            }
        }

        val fillR = Color.red(item.fillColor)
        val fillG = Color.green(item.fillColor)
        val fillB = Color.blue(item.fillColor)
        val borderMargin = 3

        // Erase the full eroded interior of the enclosed bubble (cleans both main kanji and stripped
        // furigana/punctuation sitting elsewhere inside the same bubble) while leaving the drawn ink outline intact.
        for (ry in 1 until rh - 1) {
            val sL = rowMinX[ry] + borderMargin
            val sR = rowMaxX[ry] - borderMargin
            if (sR <= sL) continue
            val imgRow = (roi.top + ry) * imgW
            for (rx in sL..sR) {
                val sT = colMinY[rx] + borderMargin
                val sB = colMaxY[rx] - borderMargin
                if (ry < sT || ry > sB) continue
                val distEdge = min(min(rx - sL, sR - rx), min(ry - sT, sB - ry))
                val pIdx = imgRow + roi.left + rx
                if (distEdge >= 1) {
                    pixels[pIdx] = item.fillColor
                } else {
                    // 1px soft edge feather avoids harsh aliasing against warm/textured bubble paper
                    val old = pixels[pIdx]
                    pixels[pIdx] = Color.rgb(
                        (fillR * 3 + Color.red(old)) shr 2,
                        (fillG * 3 + Color.green(old)) shr 2,
                        (fillB * 3 + Color.blue(old)) shr 2,
                    )
                }
            }
        }
    }

    private fun borderRingMatchesBg(bitmap: Bitmap, rect: Rect, bgColor: Int): Float {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        val bgR = Color.red(bgColor)
        val bgG = Color.green(bgColor)
        val bgB = Color.blue(bgColor)
        val stepX = max(1, rect.width() / 6)
        val stepY = max(1, rect.height() / 6)
        var hits = 0
        var total = 0

        fun probe(x: Int, y: Int) {
            val c = bitmap.getPixel(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
            if (abs(Color.red(c) - bgR) <= 40 &&
                abs(Color.green(c) - bgG) <= 40 &&
                abs(Color.blue(c) - bgB) <= 40
            ) {
                hits++
            }
            total++
        }

        for (i in 0..6) {
            probe(rect.left + i * stepX, rect.top - 3)
            probe(rect.left + i * stepX, rect.bottom + 3)
            probe(rect.left - 3, rect.top + i * stepY)
            probe(rect.right + 3, rect.top + i * stepY)
        }
        return if (total > 0) hits.toFloat() / total else 0f
    }

    /**
     * Cleans open / broken-outline speech bubbles using a soft elliptical feathered fill
     * centered on the OCR region so nearby hair or panel art outside the ellipse stays untouched.
     */
    private fun cleanOpenBubble(pixels: IntArray, imgW: Int, imgH: Int, item: LocatedBubble) {
        val padX = max(6, (item.ocrRect.width() * 0.14f).toInt())
        val padY = max(5, (item.ocrRect.height() * 0.12f).toInt())
        val left = (item.ocrRect.left - padX).coerceAtLeast(0)
        val top = (item.ocrRect.top - padY).coerceAtLeast(0)
        val right = (item.ocrRect.right + padX).coerceAtMost(imgW - 1)
        val bottom = (item.ocrRect.bottom + padY).coerceAtMost(imgH - 1)
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val rx = max(8f, (right - left) / 2f)
        val ry = max(8f, (bottom - top) / 2f)
        val fillR = Color.red(item.fillColor)
        val fillG = Color.green(item.fillColor)
        val fillB = Color.blue(item.fillColor)

        for (y in top..bottom) {
            val ny = (y - cy) / ry
            val ny2 = ny * ny
            if (ny2 > 1f) continue
            val row = y * imgW
            for (x in left..right) {
                val nx = (x - cx) / rx
                val dist2 = nx * nx + ny2
                if (dist2 > 1f) continue
                val pIdx = row + x
                if (dist2 <= 0.72f) {
                    pixels[pIdx] = item.fillColor
                } else {
                    val alpha = ((1f - dist2) / 0.28f).coerceIn(0f, 1f)
                    val old = pixels[pIdx]
                    pixels[pIdx] = Color.rgb(
                        (fillR * alpha + Color.red(old) * (1f - alpha)).roundToInt(),
                        (fillG * alpha + Color.green(old) * (1f - alpha)).roundToInt(),
                        (fillB * alpha + Color.blue(old) * (1f - alpha)).roundToInt(),
                    )
                }
            }
        }
    }

    /**
     * Directional distance-weighted diffusion inpainting for text sitting directly on artwork.
     * Cardinal neighbors get 2x weight vs diagonal neighbors to better preserve gradients and lines.
     */
    private fun inpaintArtworkText(pixels: IntArray, imgW: Int, imgH: Int, item: LocatedBubble) {
        val pad = 7
        val roi = Rect(
            (item.ocrRect.left - pad).coerceAtLeast(0),
            (item.ocrRect.top - pad).coerceAtLeast(0),
            (item.ocrRect.right + pad).coerceAtMost(imgW),
            (item.ocrRect.bottom + pad).coerceAtMost(imgH),
        )
        val rw = roi.width()
        val rh = roi.height()
        if (rw < 6 || rh < 6) return

        val work = IntArray(rw * rh)
        for (ry in 0 until rh) {
            System.arraycopy(pixels, (roi.top + ry) * imgW + roi.left, work, ry * rw, rw)
        }

        var sumL = 0L
        var cntL = 0
        for (rx in 0 until rw) {
            sumL += luma(work[rx]) + luma(work[(rh - 1) * rw + rx])
            cntL += 2
        }
        for (ry in 1 until rh - 1) {
            sumL += luma(work[ry * rw]) + luma(work[ry * rw + rw - 1])
            cntL += 2
        }
        val avgBg = (sumL / max(1, cntL)).toInt()

        val iL = (item.ocrRect.left - roi.left).coerceIn(2, rw - 3)
        val iT = (item.ocrRect.top - roi.top).coerceIn(2, rh - 3)
        val iR = (item.ocrRect.right - roi.left).coerceIn(iL, rw - 3)
        val iB = (item.ocrRect.bottom - roi.top).coerceIn(iT, rh - 3)

        val rawMask = BooleanArray(rw * rh)
        var found = 0
        for (ry in iT..iB) {
            for (rx in iL..iR) {
                val l = luma(work[ry * rw + rx])
                val isInk = if (avgBg >= 128) l < avgBg - 34 else l > avgBg + 34
                if (isInk) {
                    rawMask[ry * rw + rx] = true
                    found++
                }
            }
        }
        if (found < 10) {
            for (ry in iT..iB) {
                for (rx in iL..iR) rawMask[ry * rw + rx] = true
            }
        }

        val mask = BooleanArray(rw * rh)
        for (ry in 2 until rh - 2) {
            for (rx in 2 until rw - 2) {
                if (rawMask[ry * rw + rx]) {
                    for (dy in -2..2) {
                        val row = (ry + dy) * rw
                        for (dx in -2..2) mask[row + rx + dx] = true
                    }
                }
            }
        }

        val known = BooleanArray(rw * rh) { !mask[it] }
        val nextKnown = BooleanArray(rw * rh)
        val nextWork = work.clone()

        for (pass in 0 until 24) {
            var remaining = 0
            System.arraycopy(known, 0, nextKnown, 0, known.size)
            System.arraycopy(work, 0, nextWork, 0, work.size)
            for (ry in 1 until rh - 1) {
                val base = ry * rw
                for (rx in 1 until rw - 1) {
                    val idx = base + rx
                    if (known[idx]) continue
                    remaining++
                    var rS = 0
                    var gS = 0
                    var bS = 0
                    var wSum = 0
                    for (dy in -1..1) {
                        val nRow = (ry + dy) * rw
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nIdx = nRow + rx + dx
                            if (known[nIdx]) {
                                val wt = if (dx == 0 || dy == 0) 2 else 1
                                val px = work[nIdx]
                                rS += Color.red(px) * wt
                                gS += Color.green(px) * wt
                                bS += Color.blue(px) * wt
                                wSum += wt
                            }
                        }
                    }
                    if (wSum > 0) {
                        nextWork[idx] = Color.rgb(rS / wSum, gS / wSum, bS / wSum)
                        nextKnown[idx] = true
                    }
                }
            }
            System.arraycopy(nextWork, 0, work, 0, work.size)
            System.arraycopy(nextKnown, 0, known, 0, known.size)
            if (remaining == 0) break
        }

        for (ry in 0 until rh) {
            System.arraycopy(work, ry * rw, pixels, (roi.top + ry) * imgW + roi.left, rw)
        }
    }

    private fun detectTone(text: String): TextTone {
        val trimmed = text.trim()
        if ((trimmed.startsWith("(") && trimmed.endsWith(")")) ||
            trimmed.startsWith("...") ||
            trimmed.startsWith("…")
        ) {
            return TextTone.THOUGHT
        }
        val exclamations = trimmed.count { it == '!' || it == '！' }
        if (exclamations >= 2 || (exclamations == 1 && trimmed.length <= 28)) {
            return TextTone.SHOUT
        }
        return TextTone.NORMAL
    }

    private fun typesetBubble(
        canvas: Canvas,
        imgW: Int,
        imgH: Int,
        item: LocatedBubble,
        typeface: Typeface,
        allCaps: Boolean,
        scale: Float,
        placedArtworkRects: MutableList<Rect>,
    ) {
        val tone = detectTone(item.translatedText)
        val text = if (allCaps) item.translatedText.uppercase(Locale.getDefault()) else item.translatedText
        if (text.isEmpty()) return

        val targetRect = Rect(item.safeTextRect)
        if (!item.usesCleanPaperFill && targetRect.width() < 90 && text.length > 4) {
            val extra = min(imgW / 6, (90 - targetRect.width()) / 2)
            targetRect.left = (targetRect.left - extra).coerceAtLeast(8)
            targetRect.right = (targetRect.right + extra).coerceAtMost(imgW - 8)
        }

        if (!item.usesCleanPaperFill) {
            resolveArtworkCollision(targetRect, placedArtworkRects, imgH)
            placedArtworkRects.add(Rect(targetRect))
        }

        val padH = max(4, (targetRect.width() * 0.045f).toInt())
        val padV = max(4, (targetRect.height() * 0.045f).toInt())
        val availW = max(20, targetRect.width() - padH * 2)
        val availH = max(20, targetRect.height() - padV * 2)

        val toneBoost = when (tone) {
            TextTone.SHOUT -> 1.08f
            TextTone.THOUGHT -> 0.94f
            TextTone.NORMAL -> 1.0f
        }
        val baseUnit = max(14f, min(imgW, imgH) / 56f)
        val minPx = max(11f, baseUnit * 0.65f * scale)
        val maxPx = max(minPx + 4f, baseUnit * 2.25f * scale * toneBoost)

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            if (tone == TextTone.SHOUT) isFakeBoldText = true
            if (tone == TextTone.THOUGHT) textSkewX = -0.16f
            color = if (!item.usesCleanPaperFill) {
                if (item.isDarkBubble) Color.WHITE else Color.rgb(18, 18, 22)
            } else {
                item.textColor
            }
        }

        val longestWord = text.split(Regex("\\s+")).maxByOrNull { it.length }.orEmpty()
        val useOvalIndents = item.shape == BubbleShape.OVAL &&
            item.rowLeftFrac != null &&
            item.rowRightFrac != null &&
            availW >= 64 &&
            availH >= 56

        var lo = minPx
        var hi = maxPx
        var best = lo
        repeat(9) {
            val mid = (lo + hi) / 2f
            paint.textSize = mid
            val wordFits = longestWord.length <= 2 || paint.measureText(longestWord) <= availW * 0.96f
            val layout = buildShapedLayout(text, availW, availH, paint, item, useOvalIndents)
            if (layout.height <= availH && (wordFits || mid <= minPx * 1.15f)) {
                best = mid
                lo = mid
            } else {
                hi = mid
            }
        }

        paint.textSize = best
        val fillLayout = buildShapedLayout(text, availW, availH, paint, item, useOvalIndents)
        val offsetX = targetRect.left + padH.toFloat()
        val offsetY = targetRect.top + padV + max(0f, (availH - fillLayout.height) / 2f)

        canvas.save()
        canvas.translate(offsetX, offsetY)
        if (!item.usesCleanPaperFill) {
            val strokePaint = TextPaint(paint).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeWidth = max(3f, best * 0.18f)
                color = if (item.isDarkBubble) Color.rgb(16, 16, 20) else Color.rgb(252, 252, 250)
            }
            buildShapedLayout(text, availW, availH, strokePaint, item, useOvalIndents).draw(canvas)
        }
        fillLayout.draw(canvas)
        canvas.restore()
    }

    private fun resolveArtworkCollision(candidate: Rect, placed: List<Rect>, imgH: Int) {
        for (other in placed) {
            if (!Rect.intersects(candidate, other)) continue
            val overlapH = min(candidate.bottom, other.bottom) - max(candidate.top, other.top)
            if (overlapH <= 0) continue
            val shift = overlapH + 4
            if (candidate.centerY() >= other.centerY() && candidate.bottom + shift <= imgH - 8) {
                candidate.offset(0, shift)
            } else if (candidate.top - shift >= 8) {
                candidate.offset(0, -shift)
            }
        }
    }

    /**
     * Wraps text with per-line horizontal indents matching the bubble's oval flood-fill contour so
     * top and bottom lines curve cleanly inside rounded speech bubbles instead of clipping corners.
     */
    private fun buildShapedLayout(
        text: String,
        widthPx: Int,
        availHeightPx: Int,
        paint: TextPaint,
        item: LocatedBubble,
        useOvalIndents: Boolean,
    ): StaticLayout {
        val baseLayout = buildBalancedLayout(text, widthPx, paint, null, null)
        if (!useOvalIndents || baseLayout.lineCount < 3) return baseLayout

        val leftFrac = item.rowLeftFrac ?: return baseLayout
        val rightFrac = item.rowRightFrac ?: return baseLayout
        val lines = baseLayout.lineCount.coerceAtMost(10)
        val estBlockH = min(availHeightPx, baseLayout.height)
        val topFrac = ((availHeightPx - estBlockH) / 2f / availHeightPx.coerceAtLeast(1)).coerceIn(0.05f, 0.35f)
        val blockFrac = (estBlockH.toFloat() / availHeightPx.coerceAtLeast(1)).coerceIn(0.3f, 0.9f)

        val leftIndents = IntArray(lines)
        val rightIndents = IntArray(lines)
        val maxIndent = (widthPx * 0.24f).toInt()

        for (lineIdx in 0 until lines) {
            val yFrac = (topFrac + blockFrac * ((lineIdx + 0.5f) / lines)).coerceIn(0.06f, 0.94f)
            val band = (yFrac * (leftFrac.size - 1)).roundToInt().coerceIn(0, leftFrac.size - 1)
            val li = (leftFrac[band] * widthPx * 0.85f).roundToInt().coerceIn(0, maxIndent)
            val ri = (rightFrac[band] * widthPx * 0.85f).roundToInt().coerceIn(0, maxIndent)
            if (widthPx - li - ri >= 36) {
                leftIndents[lineIdx] = li
                rightIndents[lineIdx] = ri
            }
        }

        val shaped = buildBalancedLayout(text, widthPx, paint, leftIndents, rightIndents)
        return if (shaped.height <= availHeightPx || shaped.lineCount <= baseLayout.lineCount + 1) {
            shaped
        } else {
            baseLayout
        }
    }

    private fun buildBalancedLayout(
        text: String,
        widthPx: Int,
        paint: TextPaint,
        leftIndents: IntArray?,
        rightIndents: IntArray?,
    ): StaticLayout =
        StaticLayout.Builder
            .obtain(text, 0, text.length, paint, max(1, widthPx))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
            .setLineSpacing(0f, 1.04f)
            .setIncludePad(false)
            .apply {
                if (leftIndents != null && rightIndents != null) {
                    setIndents(leftIndents, rightIndents)
                }
            }
            .build()

    private data class BgSample(val color: Int, val luma: Int, val spread: Int)

    private fun sampleDominantBg(bitmap: Bitmap, rect: Rect): BgSample {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        val lumas = ArrayList<Int>(32)
        val reds = ArrayList<Int>(32)
        val greens = ArrayList<Int>(32)
        val blues = ArrayList<Int>(32)

        val stepX = max(1, rect.width() / 6)
        val stepY = max(1, rect.height() / 6)

        fun add(x: Int, y: Int) {
            val px = bitmap.getPixel(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            lumas.add((77 * r + 150 * g + 29 * b) shr 8)
            reds.add(r)
            greens.add(g)
            blues.add(b)
        }

        for (i in 0..6) {
            val x = rect.left + i * stepX
            val y = rect.top + i * stepY
            add(x, rect.top - 2)
            add(x, rect.bottom + 2)
            add(rect.left - 2, y)
            add(rect.right + 2, y)
        }
        if (lumas.isEmpty()) return BgSample(Color.rgb(252, 252, 250), 251, 0)

        val sorted = lumas.sorted()
        val median = sorted[sorted.size / 2]
        val spread = sorted[(sorted.size * 3) / 4] - sorted[sorted.size / 4]
        var rS = 0L
        var gS = 0L
        var bS = 0L
        var c = 0
        for (i in lumas.indices) {
            if (abs(lumas[i] - median) <= 24) {
                rS += reds[i]
                gS += greens[i]
                bS += blues[i]
                c++
            }
        }
        val color = if (c > 0) {
            Color.rgb((rS / c).toInt(), (gS / c).toInt(), (bS / c).toInt())
        } else if (median < 120) {
            Color.rgb(22, 23, 28)
        } else {
            Color.rgb(252, 252, 250)
        }
        return BgSample(color, median, spread)
    }

    private fun luma(color: Int): Int =
        (77 * Color.red(color) + 150 * Color.green(color) + 29 * Color.blue(color)) shr 8
}
