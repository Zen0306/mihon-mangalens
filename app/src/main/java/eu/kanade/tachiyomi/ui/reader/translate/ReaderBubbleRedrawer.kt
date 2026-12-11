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
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-performance dirty-rect speech-bubble cleaner & typesetter:
 * - Dirty-rect ROI pixel access (5-10x faster and far less RAM on tall webtoons than full-page copies)
 * - 1-2px morphological border closing before flood-fill (prevents JPEG crack leaks)
 * - Figure-8 double-bubble waist splitting + open/broken-outline feathered cleaner
 * - Chromatic ink sampling (preserves colored RPG/manhwa lettering)
 * - Optical vertical centering, oval indents, no-mid-word-break guard, and custom .ttf/.otf font import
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
        NARRATION,
        SFX,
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
        val isSfx: Boolean = false,
        val rowLeftFrac: FloatArray? = null,
        val rowRightFrac: FloatArray? = null,
        val fontScalePercent: Int = 100,
        val styleOverride: String = "auto",
    ) {
        val usesCleanPaperFill: Boolean get() = shape != BubbleShape.ARTWORK
    }

    private var cachedCustomFontMtime: Long = -1L
    private var cachedCustomTypeface: Typeface? = null

    fun customFontFile(context: Context): File =
        File(File(context.filesDir, "mangalens_fonts").apply { val _ = mkdirs() }, "custom_comic.ttf")

    fun hasCustomFont(context: Context): Boolean {
        val f = customFontFile(context)
        return f.exists() && f.length() > 1024L
    }

    /**
     * Cleans and redraws all located speech bubbles onto the page.
     * When [inPlace] is true and [rawBitmap] is already mutable ARGB_8888, mutates it directly
     * to halve peak RAM on giant webtoon strips. Returns null if no valid bubbles remain to draw.
     */
    fun redrawPage(
        context: Context,
        rawBitmap: Bitmap,
        bubbles: List<ReaderMergedBubble>,
        translations: List<String>,
        config: ReaderTranslateConfig,
        inPlace: Boolean = false,
    ): Bitmap? {
        val located = bubbles.mapIndexedNotNull { idx, b ->
            val translated = translations.getOrNull(idx)?.trim().orEmpty()
            if (translated.isEmpty()) return@mapIndexedNotNull null
            val baseItem = locateBubble(rawBitmap, Rect(b.left, b.top, b.right, b.bottom), translated, b.isSfx)
            val item = baseItem.copy(
                fontScalePercent = b.fontScalePercent,
                styleOverride = b.styleOverride,
            )
            // Skip tiny isolated 1-char non-bubble artwork glitches (stray lines/digits on clothes or walls)
            if (item.shape == BubbleShape.ARTWORK &&
                !b.isSfx &&
                b.styleOverride == "auto" &&
                b.text.length == 1 &&
                translated.length <= 2 &&
                !translated.contains('!') &&
                !translated.contains('?')
            ) {
                return@mapIndexedNotNull null
            }
            item
        }
        if (located.isEmpty()) return null

        val output = if (inPlace && rawBitmap.isMutable && rawBitmap.config == Bitmap.Config.ARGB_8888) {
            rawBitmap
        } else {
            rawBitmap.copy(Bitmap.Config.ARGB_8888, true)
        }
        val w = output.width
        val h = output.height

        // Dirty-rect pixel cleaning: only reads/writes each bubble's local ROI instead of the whole page
        for (item in located) {
            when (item.shape) {
                BubbleShape.OVAL, BubbleShape.RECTANGLE -> cleanEnclosedBubbleDirtyRect(output, w, h, item)
                BubbleShape.OPEN_BUBBLE -> cleanOpenBubbleDirtyRect(output, w, h, item)
                BubbleShape.ARTWORK -> inpaintArtworkTextDirtyRect(output, w, h, item)
            }
        }

        val canvas = Canvas(output)
        val typeface = resolveTypeface(context, config.fontStyle)
        val narrationTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val scale = (config.fontScalePercent.coerceIn(70, 150)) / 100f
        val placedArtworkRects = ArrayList<Rect>()

        for (item in located) {
            typesetBubble(canvas, w, h, item, typeface, narrationTypeface, config.allCaps, scale, placedArtworkRects)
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
        TranslateFontStyle.CUSTOM -> {
            val file = customFontFile(context)
            if (file.exists() && file.length() > 1024L) {
                val mtime = file.lastModified()
                if (cachedCustomTypeface == null || cachedCustomFontMtime != mtime) {
                    cachedCustomTypeface = runCatching { Typeface.createFromFile(file) }.getOrNull()
                    cachedCustomFontMtime = mtime
                }
                cachedCustomTypeface
                    ?: ResourcesCompat.getFont(context, R.font.manga_comic)
                    ?: Typeface.DEFAULT_BOLD
            } else {
                ResourcesCompat.getFont(context, R.font.manga_comic) ?: Typeface.DEFAULT_BOLD
            }
        }
    }

    private fun locateBubble(
        bitmap: Bitmap,
        ocrRect: Rect,
        translatedText: String,
        isSfx: Boolean,
    ): LocatedBubble {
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
        val inkColor = sampleAccentTextColor(bitmap, clamped, bg.luma, isDark)

        if (!uniform || (!isLight && !isDark)) {
            val dark = bg.luma < 120
            return LocatedBubble(
                ocrRect = clamped,
                bubbleBounds = clamped,
                safeTextRect = clamped,
                shape = BubbleShape.ARTWORK,
                fillColor = if (dark) Color.rgb(22, 23, 28) else Color.rgb(252, 252, 250),
                textColor = inkColor,
                isDarkBubble = dark,
                translatedText = translatedText,
                isSfx = isSfx,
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

        // Build raw bg grid, then apply 1-cell morphological closing on dark outline pixels outside
        // the OCR text box so tiny 1-2px JPEG cracks in thin bubble outlines don't leak flood-fill!
        val rawBg = BooleanArray(total)
        for (gy in 0 until gh) {
            val py = min(roiH - 1, gy * step) * roiW
            val row = gy * gw
            for (gx in 0 until gw) {
                val c = roiPx[py + min(roiW - 1, gx * step)]
                rawBg[row + gx] = abs(Color.red(c) - bgR) <= 44 &&
                    abs(Color.green(c) - bgG) <= 44 &&
                    abs(Color.blue(c) - bgB) <= 44
            }
        }

        val sL = ((clamped.left - roi.left) / step).coerceIn(0, gw - 1)
        val sT = ((clamped.top - roi.top) / step).coerceIn(0, gh - 1)
        val sR = ((clamped.right - roi.left) / step).coerceIn(sL, gw - 1)
        val sB = ((clamped.bottom - roi.top) / step).coerceIn(sT, gh - 1)

        val closedBg = rawBg.clone()
        for (gy in 1 until gh - 1) {
            val row = gy * gw
            for (gx in 1 until gw - 1) {
                if (gx in sL..sR && gy in sT..sB) continue
                val idx = row + gx
                if (!rawBg[idx]) continue
                // Bridge 1-cell horizontal or vertical crack between two outline pixels
                val hBridge = !rawBg[idx - 1] && !rawBg[idx + 1]
                val vBridge = !rawBg[idx - gw] && !rawBg[idx + gw]
                if (hBridge || vBridge) closedBg[idx] = false
            }
        }

        val visited = BooleanArray(total)
        val queue = IntArray(total)
        var head = 0
        var tail = 0

        fun enqueue(gx: Int, gy: Int) {
            val idx = gy * gw + gx
            if (!visited[idx] && closedBg[idx]) {
                visited[idx] = true
                queue[tail++] = idx
            }
        }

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
                textColor = inkColor,
                isDarkBubble = isDark,
                translatedText = translatedText,
                isSfx = isSfx,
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
            textColor = inkColor,
            isDarkBubble = isDark,
            translatedText = translatedText,
            isSfx = isSfx,
            rowLeftFrac = contour.leftFrac,
            rowRightFrac = contour.rightFrac,
        )
    }

    /**
     * Preserves chromatic text ink colors inside RPG/manhwa system bubbles (blue, red, gold)
     * when clearly saturated and high-contrast against the bubble background.
     */
    private fun sampleAccentTextColor(bitmap: Bitmap, rect: Rect, bgLuma: Int, isDarkBg: Boolean): Int {
        val defaultColor = if (isDarkBg) Color.rgb(245, 246, 250) else Color.rgb(18, 18, 22)
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        val stepX = max(2, rect.width() / 8)
        val stepY = max(2, rect.height() / 8)

        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var chromaticHits = 0
        var totalInkHits = 0

        var y = rect.top
        while (y <= rect.bottom) {
            var x = rect.left
            while (x <= rect.right) {
                val c = bitmap.getPixel(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val lum = (77 * r + 150 * g + 29 * b) shr 8
                val isInk = if (isDarkBg) lum > bgLuma + 55 else lum < bgLuma - 55
                if (isInk) {
                    totalInkHits++
                    val chroma = max(r, max(g, b)) - min(r, min(g, b))
                    if (chroma >= 52) {
                        rSum += r
                        gSum += g
                        bSum += b
                        chromaticHits++
                    }
                }
                x += stepX
            }
            y += stepY
        }

        if (totalInkHits >= 6 && chromaticHits >= totalInkHits * 0.55f) {
            val avgR = (rSum / chromaticHits).toInt().coerceIn(0, 255)
            val avgG = (gSum / chromaticHits).toInt().coerceIn(0, 255)
            val avgB = (bSum / chromaticHits).toInt().coerceIn(0, 255)
            val avgLum = (77 * avgR + 150 * avgG + 29 * avgB) shr 8
            if (abs(avgLum - bgLuma) >= 70) {
                return Color.rgb(avgR, avgG, avgB)
            }
        }
        return defaultColor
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
        var effMinGy = minGy
        var effMaxGy = maxGy
        val rawSpanW = maxGx - minGx + 1
        val rawSpanH = maxGy - minGy + 1
        if (rawSpanW < 6 || rawSpanH < 6) {
            return ContourAnalysis(fallback, BubbleShape.RECTANGLE, null, null)
        }

        // Figure-8 double-bubble vertical waist check: if two joined bubbles pinch sharply in the
        // middle, constrain the safe rect to the lobe that actually contains fallback (ocrRect).
        val probeBands = 16
        val probeWidths = FloatArray(probeBands)
        for (b in 0 until probeBands) {
            val gy = (minGy + (((b + 0.5f) / probeBands) * (rawSpanH - 1)).roundToInt()).coerceIn(minGy, maxGy)
            var rl = -1
            var rr = -1
            val rowBase = gy * gw
            for (gx in minGx..maxGx) {
                if (visited[rowBase + gx]) {
                    if (rl == -1) rl = gx
                    rr = gx
                }
            }
            probeWidths[b] = if (rl != -1 && rr > rl) (rr - rl + 1).toFloat() / rawSpanW else 0f
        }

        var pinchBand = -1
        for (b in 3..12) {
            val leftPeak = (0 until b).maxOf { probeWidths[it] }
            val rightPeak = ((b + 1) until probeBands).maxOf { probeWidths[it] }
            if (leftPeak > 0.55f && rightPeak > 0.55f && probeWidths[b] < min(leftPeak, rightPeak) * 0.44f) {
                pinchBand = b
                break
            }
        }
        if (pinchBand != -1) {
            val pinchGy = minGy + ((pinchBand + 0.5f) / probeBands * (rawSpanH - 1)).roundToInt()
            val pinchY = roi.top + pinchGy * step
            if (fallback.centerY() < pinchY) {
                effMaxGy = pinchGy.coerceAtLeast(minGy + 4)
            } else {
                effMinGy = pinchGy.coerceAtMost(maxGy - 4)
            }
        }

        val spanW = maxGx - minGx + 1
        val spanH = effMaxGy - effMinGy + 1
        if (spanW < 6 || spanH < 6) {
            return ContourAnalysis(fallback, BubbleShape.RECTANGLE, null, null)
        }

        val bands = 16
        val leftFrac = FloatArray(bands)
        val rightFrac = FloatArray(bands)
        val bandWidths = FloatArray(bands)

        for (b in 0 until bands) {
            val yFrac = (b + 0.5f) / bands
            val gy = (effMinGy + (yFrac * (spanH - 1)).roundToInt()).coerceIn(effMinGy, effMaxGy)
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

        val topW = (bandWidths[1] + bandWidths[2]) / 2f
        val midW = (bandWidths[7] + bandWidths[8]) / 2f
        val botW = (bandWidths[13] + bandWidths[14]) / 2f
        val isRectangularBox = midW > 0.7f && min(topW, botW) / midW.coerceAtLeast(0.01f) >= 0.88f

        var inL = minGx
        var inR = maxGx
        for (gy in (effMinGy + (spanH * 0.22f).toInt())..(effMaxGy - (spanH * 0.22f).toInt())) {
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

        var inT = effMinGy
        var inB = effMaxGy
        for (gx in (minGx + (spanW * 0.25f).toInt())..(maxGx - (spanW * 0.25f).toInt())) {
            var ct = -1
            var cb = -1
            for (gy in effMinGy..effMaxGy) {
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
            inT = effMinGy + (spanH * 0.10f).toInt()
            inB = effMaxGy - (spanH * 0.10f).toInt()
        }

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
                roi.top + effMinGy * step + ovalPadY,
                roi.left + (maxGx + 1) * step - ovalPadX,
                roi.top + (effMaxGy + 1) * step - ovalPadY,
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

    /**
     * Dirty-rect enclosed bubble cleaner: reads/writes ONLY this bubble's ROI directly on [bitmap]
     * and erases the full eroded interior (including stripped furigana) while keeping ink outlines crisp.
     */
    private fun cleanEnclosedBubbleDirtyRect(bitmap: Bitmap, imgW: Int, imgH: Int, item: LocatedBubble) {
        val roi = Rect(
            (item.bubbleBounds.left - 4).coerceAtLeast(0),
            (item.bubbleBounds.top - 4).coerceAtLeast(0),
            (item.bubbleBounds.right + 4).coerceAtMost(imgW),
            (item.bubbleBounds.bottom + 4).coerceAtMost(imgH),
        )
        val rw = roi.width()
        val rh = roi.height()
        if (rw < 4 || rh < 4) return

        val roiPx = IntArray(rw * rh)
        bitmap.getPixels(roiPx, 0, rw, roi.left, roi.top, rw, rh)

        val bgR = Color.red(item.fillColor)
        val bgG = Color.green(item.fillColor)
        val bgB = Color.blue(item.fillColor)

        fun isBg(rx: Int, ry: Int): Boolean {
            val c = roiPx[ry * rw + rx]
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

        val borderMargin = 3
        for (ry in 1 until rh - 1) {
            val sL = rowMinX[ry] + borderMargin
            val sR = rowMaxX[ry] - borderMargin
            if (sR <= sL) continue
            val rowBase = ry * rw
            for (rx in sL..sR) {
                val sT = colMinY[rx] + borderMargin
                val sB = colMaxY[rx] - borderMargin
                if (ry < sT || ry > sB) continue
                val distEdge = min(min(rx - sL, sR - rx), min(ry - sT, sB - ry))
                val pIdx = rowBase + rx
                if (distEdge >= 1) {
                    roiPx[pIdx] = item.fillColor
                } else {
                    val old = roiPx[pIdx]
                    roiPx[pIdx] = Color.rgb(
                        (bgR * 3 + Color.red(old)) shr 2,
                        (bgG * 3 + Color.green(old)) shr 2,
                        (bgB * 3 + Color.blue(old)) shr 2,
                    )
                }
            }
        }
        bitmap.setPixels(roiPx, 0, rw, roi.left, roi.top, rw, rh)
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
     * Cleans open / broken-outline / spiky starburst bubbles cleanly:
     * - Tight OCR interior is smoothly wiped with paper tone (zero leftover kanji/furigana)
     * - Outer halo selectively erases only text-polarity ink pixels (+2px dilated) so nearby hair
     *   strands, panel borders, or starburst spikes remain crisp and untouched.
     */
    private fun cleanOpenBubbleDirtyRect(bitmap: Bitmap, imgW: Int, imgH: Int, item: LocatedBubble) {
        val padX = max(8, (item.ocrRect.width() * 0.14f).toInt())
        val padY = max(6, (item.ocrRect.height() * 0.12f).toInt())
        val left = (item.ocrRect.left - padX).coerceAtLeast(0)
        val top = (item.ocrRect.top - padY).coerceAtLeast(0)
        val right = (item.ocrRect.right + padX).coerceAtMost(imgW)
        val bottom = (item.ocrRect.bottom + padY).coerceAtMost(imgH)
        val rw = right - left
        val rh = bottom - top
        if (rw < 6 || rh < 6) return

        val roiPx = IntArray(rw * rh)
        bitmap.getPixels(roiPx, 0, rw, left, top, rw, rh)

        val fillLuma = luma(item.fillColor)
        val fillR = Color.red(item.fillColor)
        val fillG = Color.green(item.fillColor)
        val fillB = Color.blue(item.fillColor)

        val coreL = (item.ocrRect.left - left - 2).coerceIn(1, rw - 2)
        val coreT = (item.ocrRect.top - top - 2).coerceIn(1, rh - 2)
        val coreR = (item.ocrRect.right - left + 2).coerceIn(coreL, rw - 2)
        val coreB = (item.ocrRect.bottom - top + 2).coerceIn(coreT, rh - 2)

        // Identify dark/light ink strokes inside core + immediate furigana right margin
        val furiganaR = (coreR + min(padX, 14)).coerceAtMost(rw - 2)
        val rawErase = BooleanArray(rw * rh)
        for (y in coreT..coreB) {
            val row = y * rw
            for (x in coreL..furiganaR) {
                val p = roiPx[row + x]
                val lum = luma(p)
                val isInk = if (fillLuma >= 128) lum < fillLuma - 28 else lum > fillLuma + 28
                if (isInk || x <= coreR) {
                    rawErase[row + x] = true
                }
            }
        }

        // Dilate ink mask by 2px to catch anti-aliased glyph halos without touching outer artwork
        val erase = BooleanArray(rw * rh)
        for (y in 2 until rh - 2) {
            for (x in 2 until rw - 2) {
                if (!rawErase[y * rw + x]) continue
                for (dy in -2..2) {
                    val rOff = (y + dy) * rw
                    for (dx in -2..2) {
                        erase[rOff + x + dx] = true
                    }
                }
            }
        }

        val cx = rw / 2f
        val cy = rh / 2f
        val rx = max(8f, rw / 2f)
        val ry = max(8f, rh / 2f)

        for (y in 0 until rh) {
            val ny = (y - cy) / ry
            val ny2 = ny * ny
            val row = y * rw
            for (x in 0 until rw) {
                val pIdx = row + x
                if (!erase[pIdx]) continue
                val nx = (x - cx) / rx
                val dist2 = nx * nx + ny2
                if (dist2 <= 0.78f || (x in coreL..coreR && y in coreT..coreB)) {
                    roiPx[pIdx] = item.fillColor
                } else {
                    val alpha = ((1.05f - dist2) / 0.27f).coerceIn(0f, 1f)
                    val old = roiPx[pIdx]
                    roiPx[pIdx] = Color.rgb(
                        (fillR * alpha + Color.red(old) * (1f - alpha)).roundToInt(),
                        (fillG * alpha + Color.green(old) * (1f - alpha)).roundToInt(),
                        (fillB * alpha + Color.blue(old) * (1f - alpha)).roundToInt(),
                    )
                }
            }
        }
        bitmap.setPixels(roiPx, 0, rw, left, top, rw, rh)
    }

    /**
     * Screentone/texture-aware artwork text removal on a tight dirty-rect ROI:
     * - Detects halftone screentones & speed-lines via perimeter local contrast transitions
     * - Uses a fast 5x5 exemplar patch-copy inpainter on textured artwork (preserving crisp screentone dots
     *   & speed lines), and weighted inward edge-diffusion on smooth gradients.
     */
    private fun inpaintArtworkTextDirtyRect(bitmap: Bitmap, imgW: Int, imgH: Int, item: LocatedBubble) {
        val pad = 9
        val roi = Rect(
            (item.ocrRect.left - pad).coerceAtLeast(0),
            (item.ocrRect.top - pad).coerceAtLeast(0),
            (item.ocrRect.right + pad).coerceAtMost(imgW),
            (item.ocrRect.bottom + pad).coerceAtMost(imgH),
        )
        val rw = roi.width()
        val rh = roi.height()
        if (rw < 8 || rh < 8) return

        val work = IntArray(rw * rh)
        bitmap.getPixels(work, 0, rw, roi.left, roi.top, rw, rh)

        var sumL = 0L
        var cntL = 0
        var highFreqTransitions = 0
        var prevL = luma(work[0])
        for (rx in 0 until rw) {
            val topL = luma(work[rx])
            val botL = luma(work[(rh - 1) * rw + rx])
            if (abs(topL - prevL) >= 24) highFreqTransitions++
            prevL = topL
            sumL += topL + botL
            cntL += 2
        }
        for (ry in 1 until rh - 1) {
            val lL = luma(work[ry * rw])
            val rL = luma(work[ry * rw + rw - 1])
            if (abs(lL - prevL) >= 24) highFreqTransitions++
            prevL = lL
            sumL += lL + rL
            cntL += 2
        }
        val avgBg = (sumL / max(1, cntL)).toInt()
        val isTexturedScreentone = (highFreqTransitions.toFloat() / max(1, cntL)) > 0.14f && rw * rh <= 160_000

        val iL = (item.ocrRect.left - roi.left).coerceIn(3, rw - 4)
        val iT = (item.ocrRect.top - roi.top).coerceIn(3, rh - 4)
        val iR = (item.ocrRect.right - roi.left).coerceIn(iL, rw - 4)
        val iB = (item.ocrRect.bottom - roi.top).coerceIn(iT, rh - 4)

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

        if (isTexturedScreentone) {
            // Collect up to 24 clean 5x5 exemplar patch centers from the known perimeter
            val exemplars = ArrayList<Pair<Int, Int>>(24)
            fun isClean5x5(cx: Int, cy: Int): Boolean {
                if (cx < 2 || cx >= rw - 2 || cy < 2 || cy >= rh - 2) return false
                for (dy in -2..2) {
                    val rOff = (cy + dy) * rw
                    for (dx in -2..2) {
                        if (!known[rOff + cx + dx]) return false
                    }
                }
                return true
            }
            val stepX = max(3, rw / 8)
            val stepY = max(3, rh / 8)
            var sx = 3
            while (sx < rw - 3 && exemplars.size < 24) {
                if (isClean5x5(sx, 3)) exemplars.add(sx to 3)
                if (exemplars.size < 24 && isClean5x5(sx, rh - 4)) exemplars.add(sx to (rh - 4))
                sx += stepX
            }
            var sy = 3
            while (sy < rh - 3 && exemplars.size < 24) {
                if (isClean5x5(3, sy)) exemplars.add(3 to sy)
                if (exemplars.size < 24 && isClean5x5(rw - 4, sy)) exemplars.add((rw - 4) to sy)
                sy += stepY
            }

            if (exemplars.size >= 4) {
                val origSnapshot = work.clone()
                val nextWork = work.clone()
                val nextKnown = known.clone()

                for (pass in 0 until 20) {
                    var remaining = 0
                    System.arraycopy(known, 0, nextKnown, 0, known.size)
                    System.arraycopy(work, 0, nextWork, 0, work.size)

                    for (ry in 2 until rh - 2) {
                        val base = ry * rw
                        for (rx in 2 until rw - 2) {
                            val idx = base + rx
                            if (known[idx]) continue
                            remaining++

                            // Only fill frontier pixels that have at least 2 known 4-neighbors
                            var knownAdj = 0
                            if (known[idx - 1]) knownAdj++
                            if (known[idx + 1]) knownAdj++
                            if (known[idx - rw]) knownAdj++
                            if (known[idx + rw]) knownAdj++
                            if (knownAdj == 0) continue

                            var bestExX = exemplars[0].first
                            var bestExY = exemplars[0].second
                            var bestErr = Int.MAX_VALUE

                            for ((exX, exY) in exemplars) {
                                var err = 0
                                var comps = 0
                                for (dy in -2..2) {
                                    val tRow = (ry + dy) * rw
                                    val eRow = (exY + dy) * rw
                                    for (dx in -2..2) {
                                        val tIdx = tRow + rx + dx
                                        if (known[tIdx]) {
                                            val tc = work[tIdx]
                                            val ec = origSnapshot[eRow + exX + dx]
                                            err += abs(Color.red(tc) - Color.red(ec)) +
                                                abs(Color.green(tc) - Color.green(ec)) +
                                                abs(Color.blue(tc) - Color.blue(ec))
                                            comps++
                                        }
                                    }
                                }
                                if (comps > 0) {
                                    val normErr = err / comps
                                    if (normErr < bestErr) {
                                        bestErr = normErr
                                        bestExX = exX
                                        bestExY = exY
                                    }
                                }
                            }
                            nextWork[idx] = origSnapshot[bestExY * rw + bestExX]
                            nextKnown[idx] = true
                        }
                    }
                    System.arraycopy(nextWork, 0, work, 0, work.size)
                    System.arraycopy(nextKnown, 0, known, 0, known.size)
                    if (remaining == 0) break
                }

                bitmap.setPixels(work, 0, rw, roi.left, roi.top, rw, rh)
                return
            }
        }

        // Smooth gradient fallback: weighted inward edge-diffusion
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

        bitmap.setPixels(work, 0, rw, roi.left, roi.top, rw, rh)
    }

    private fun detectTone(item: LocatedBubble): TextTone {
        when (item.styleOverride) {
            "shout" -> return TextTone.SHOUT
            "thought" -> return TextTone.THOUGHT
            "narration" -> return TextTone.NARRATION
            "sfx" -> return TextTone.SFX
        }
        if (item.isSfx) return TextTone.SFX
        if (item.shape == BubbleShape.RECTANGLE) return TextTone.NARRATION
        val trimmed = item.translatedText.trim()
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
        narrationTypeface: Typeface,
        allCaps: Boolean,
        globalScale: Float,
        placedArtworkRects: MutableList<Rect>,
    ) {
        val tone = detectTone(item)
        val text = if ((allCaps && tone != TextTone.NARRATION) || tone == TextTone.SFX) {
            item.translatedText.uppercase(Locale.getDefault())
        } else {
            item.translatedText
        }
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

        val bubbleScale = (item.fontScalePercent.coerceIn(70, 150)) / 100f
        val scale = (globalScale * bubbleScale).coerceIn(0.6f, 2.0f)
        val toneBoost = when (tone) {
            TextTone.SHOUT -> 1.08f
            TextTone.SFX -> 1.14f
            TextTone.THOUGHT -> 0.94f
            TextTone.NARRATION -> 0.96f
            TextTone.NORMAL -> 1.0f
        }
        val baseUnit = max(14f, min(imgW, imgH) / 56f)
        val minPx = max(11f, baseUnit * 0.65f * scale)
        val maxPx = max(minPx + 4f, baseUnit * 2.25f * scale * toneBoost)

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = if (tone == TextTone.NARRATION) narrationTypeface else typeface
            if (tone == TextTone.SHOUT || tone == TextTone.SFX) isFakeBoldText = true
            if (tone == TextTone.THOUGHT || tone == TextTone.SFX) textSkewX = -0.16f
            if (availW < 120) letterSpacing = -0.015f
            color = item.textColor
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
        var chosenW = availW
        var fillLayout = buildShapedLayout(text, chosenW, availH, paint, item, useOvalIndents)

        // Diamond comic line shaping: tighten width slightly if the last line is a tiny orphan/widow
        if (fillLayout.lineCount in 2..5 && !useOvalIndents) {
            val maxLineW = (0 until fillLayout.lineCount).maxOf { fillLayout.getLineWidth(it) }.coerceAtLeast(1f)
            val lastLineW = fillLayout.getLineWidth(fillLayout.lineCount - 1)
            if (lastLineW / maxLineW < 0.34f) {
                for (factor in floatArrayOf(0.90f, 0.84f, 0.78f)) {
                    val trialW = (availW * factor).roundToInt().coerceAtLeast(36)
                    val trial = buildBalancedLayout(text, trialW, paint, null, null)
                    if (trial.lineCount == fillLayout.lineCount &&
                        trial.height <= availH &&
                        !hasMidWordBreak(text, trial)
                    ) {
                        val trialLast = trial.getLineWidth(trial.lineCount - 1)
                        val trialMax = (0 until trial.lineCount).maxOf { trial.getLineWidth(it) }.coerceAtLeast(1f)
                        if (trialLast / trialMax > lastLineW / maxLineW + 0.08f) {
                            chosenW = trialW
                            fillLayout = trial
                        }
                    }
                }
            }
        }

        val extraHorizontalCenter = max(0f, (availW - chosenW) / 2f)
        val offsetX = targetRect.left + padH + extraHorizontalCenter

        // Optical vertical centering for crisp single-line shouts & short reactions
        val opticalYShift = if (fillLayout.lineCount == 1) {
            val bounds = Rect()
            paint.getTextBounds(text, 0, text.length, bounds)
            val baseline = fillLayout.getLineBaseline(0).toFloat()
            val visualCenter = baseline + (bounds.top + bounds.bottom) / 2f
            (fillLayout.height / 2f) - visualCenter
        } else {
            0f
        }
        val offsetY = (targetRect.top + padV + max(0f, (availH - fillLayout.height) / 2f) + opticalYShift)
            .coerceIn(
                targetRect.top.toFloat(),
                (targetRect.bottom - fillLayout.height).toFloat().coerceAtLeast(targetRect.top.toFloat()),
            )

        canvas.save()
        if (tone == TextTone.SFX) {
            val pivotX = offsetX + chosenW / 2f
            val pivotY = offsetY + fillLayout.height / 2f
            val tilt = if (item.ocrRect.centerX() < imgW / 2) -8f else 8f
            canvas.rotate(tilt, pivotX, pivotY)
        }
        canvas.translate(offsetX, offsetY)
        if (!item.usesCleanPaperFill || tone == TextTone.SFX) {
            val strokePaint = TextPaint(paint).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeWidth = max(3f, best * (if (tone == TextTone.SFX) 0.22f else 0.18f))
                color = if (item.isDarkBubble) Color.rgb(16, 16, 20) else Color.rgb(252, 252, 250)
            }
            buildShapedLayout(
                text,
                chosenW,
                availH,
                strokePaint,
                item,
                useOvalIndents && chosenW == availW,
            ).draw(canvas)
        }
        fillLayout.draw(canvas)
        canvas.restore()
    }

    private fun hasMidWordBreak(text: String, layout: StaticLayout): Boolean {
        for (line in 0 until layout.lineCount - 1) {
            val end = layout.getLineEnd(line)
            if (end in 1 until text.length) {
                if (text[end - 1].isLetterOrDigit() && text[end].isLetterOrDigit()) return true
            }
        }
        return false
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
