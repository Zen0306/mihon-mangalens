package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.min

/**
 * Manga panel-gutter detector & recursive XY-cut reading-order sorter.
 * Detects white/black horizontal and vertical panel gutters (both from bitmap pixel projections
 * and pure-bubble spatial intervals) so complex multi-column manga pages read in true panel order
 * (top-to-bottom, right-to-left for JP/ZH manga; top-to-bottom, left-to-right for webtoons).
 */
object ReaderPanelOrderer {

    /**
     * Orders [bubbles] into true manga panel reading order using pixel gutter projection on [bitmap]
     * (falling back cleanly to pure spatial XY-cut if [bitmap] is null).
     */
    fun orderBubbles(
        bubbles: List<ReaderMergedBubble>,
        imageWidth: Int,
        imageHeight: Int,
        rightToLeft: Boolean,
        bitmap: Bitmap? = null,
    ): List<ReaderMergedBubble> {
        if (bubbles.size <= 1) return bubbles

        // Build downsampled 1D row & column uniformity masks if bitmap is available
        val grid = bitmap?.let { sampleDownscaledLuma(it) }
        val fullBox = Box(0, 0, max(1, imageWidth), max(1, imageHeight))

        return recursivePanelOrder(
            bubbles = bubbles,
            region = fullBox,
            rightToLeft = rightToLeft,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            grid = grid,
            depth = 0,
        )
    }

    private data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(1)
        val height: Int get() = (bottom - top).coerceAtLeast(1)
    }

    private class LumaGrid(
        val gw: Int,
        val gh: Int,
        val imgW: Int,
        val imgH: Int,
        val lumas: IntArray,
    ) {
        fun isHorizontalGutterRow(gy: Int, gxStart: Int, gxEnd: Int): Boolean {
            val span = gxEnd - gxStart
            if (span < 4) return false
            val rowOff = gy * gw
            var whiteCount = 0
            var blackCount = 0
            for (gx in gxStart until gxEnd) {
                val v = lumas[rowOff + gx]
                if (v >= 232) {
                    whiteCount++
                } else if (v <= 28) {
                    blackCount++
                }
            }
            val threshold = (span * 0.90f).toInt()
            return whiteCount >= threshold || blackCount >= threshold
        }

        fun isVerticalGutterCol(gx: Int, gyStart: Int, gyEnd: Int): Boolean {
            val span = gyEnd - gyStart
            if (span < 4) return false
            var whiteCount = 0
            var blackCount = 0
            for (gy in gyStart until gyEnd) {
                val v = lumas[gy * gw + gx]
                if (v >= 232) {
                    whiteCount++
                } else if (v <= 28) {
                    blackCount++
                }
            }
            val threshold = (span * 0.90f).toInt()
            return whiteCount >= threshold || blackCount >= threshold
        }
    }

    private fun sampleDownscaledLuma(bitmap: Bitmap): LumaGrid? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 64 || h < 64) return null
        val gw = min(96, max(24, w / 12))
        val gh = min(144, max(24, h / 12))
        val lumas = IntArray(gw * gh)
        for (gy in 0 until gh) {
            val py = ((gy + 0.5f) * h / gh).toInt().coerceIn(0, h - 1)
            val rowOff = gy * gw
            for (gx in 0 until gw) {
                val px = ((gx + 0.5f) * w / gw).toInt().coerceIn(0, w - 1)
                val c = bitmap.getPixel(px, py)
                lumas[rowOff + gx] = (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8
            }
        }
        return LumaGrid(gw, gh, w, h, lumas)
    }

    private fun recursivePanelOrder(
        bubbles: List<ReaderMergedBubble>,
        region: Box,
        rightToLeft: Boolean,
        imageWidth: Int,
        imageHeight: Int,
        grid: LumaGrid?,
        depth: Int,
    ): List<ReaderMergedBubble> {
        if (bubbles.size <= 1 || depth >= 6) return bubbles

        // For double-page spreads at root depth, always split cleanly down the center spine first!
        val isDoubleSpread = depth == 0 && rightToLeft && imageWidth > imageHeight * 1.15f
        if (isDoubleSpread) {
            val spineX = imageWidth / 2
            val rightPage = bubbles.filter { ((it.left + it.right) / 2) >= spineX }
            val leftPage = bubbles.filter { ((it.left + it.right) / 2) < spineX }
            if (rightPage.isNotEmpty() && leftPage.isNotEmpty()) {
                return recursivePanelOrder(
                    rightPage,
                    Box(spineX, region.top, region.right, region.bottom),
                    rightToLeft,
                    imageWidth,
                    imageHeight,
                    grid,
                    depth + 1,
                ) + recursivePanelOrder(
                    leftPage,
                    Box(region.left, region.top, spineX, region.bottom),
                    rightToLeft,
                    imageWidth,
                    imageHeight,
                    grid,
                    depth + 1,
                )
            }
        }

        // 1. Prefer a clean horizontal cut (top panels always come before bottom panels in manga & webtoons)
        val hCut = findBestHorizontalCut(bubbles, region, grid)
        if (hCut != null) {
            val topGroup = bubbles.filter { ((it.top + it.bottom) / 2) < hCut }
            val bottomGroup = bubbles.filter { ((it.top + it.bottom) / 2) >= hCut }
            if (topGroup.isNotEmpty() && bottomGroup.isNotEmpty()) {
                return recursivePanelOrder(
                    topGroup,
                    Box(region.left, region.top, region.right, hCut),
                    rightToLeft,
                    imageWidth,
                    imageHeight,
                    grid,
                    depth + 1,
                ) + recursivePanelOrder(
                    bottomGroup,
                    Box(region.left, hCut, region.right, region.bottom),
                    rightToLeft,
                    imageWidth,
                    imageHeight,
                    grid,
                    depth + 1,
                )
            }
        }

        // 2. Otherwise try a clean vertical cut (right column first for RTL manga, left column first for LTR)
        val vCut = findBestVerticalCut(bubbles, region, grid)
        if (vCut != null) {
            val leftGroup = bubbles.filter { ((it.left + it.right) / 2) < vCut }
            val rightGroup = bubbles.filter { ((it.left + it.right) / 2) >= vCut }
            if (leftGroup.isNotEmpty() && rightGroup.isNotEmpty()) {
                val leftOrdered = recursivePanelOrder(
                    leftGroup,
                    Box(region.left, region.top, vCut, region.bottom),
                    rightToLeft,
                    imageWidth,
                    imageHeight,
                    grid,
                    depth + 1,
                )
                val rightOrdered = recursivePanelOrder(
                    rightGroup,
                    Box(vCut, region.top, region.right, region.bottom),
                    rightToLeft,
                    imageWidth,
                    imageHeight,
                    grid,
                    depth + 1,
                )
                return if (rightToLeft) rightOrdered + leftOrdered else leftOrdered + rightOrdered
            }
        }

        // 3. Leaf panel (no clean gutter splits left): order within the single panel
        return if (rightToLeft) {
            val rowBand = max(1, region.height / 3)
            bubbles.sortedWith(
                compareBy<ReaderMergedBubble> {
                    (it.top - region.top) / rowBand
                }.thenByDescending { it.right },
            )
        } else {
            bubbles.sortedWith(compareBy<ReaderMergedBubble> { it.top }.thenBy { it.left })
        }
    }

    private fun findBestHorizontalCut(
        bubbles: List<ReaderMergedBubble>,
        region: Box,
        grid: LumaGrid?,
    ): Int? {
        // Compute non-overlapping horizontal gap intervals between bubbles along Y
        val sorted = bubbles.sortedBy { it.top }
        var runningMaxBottom = sorted[0].bottom
        var bestCut: Int? = null
        var bestScore = -1f

        val minGapPx = max(16, (region.height * 0.025f).toInt())

        for (i in 1 until sorted.size) {
            val next = sorted[i]
            val gap = next.top - runningMaxBottom
            if (gap >= minGapPx) {
                val midY = (runningMaxBottom + next.top) / 2
                val pixelBonus = if (grid != null &&
                    hasHorizontalPixelGutter(grid, region, runningMaxBottom, next.top)
                ) {
                    2.5f
                } else {
                    1.0f
                }
                val score = gap * pixelBonus
                if (score > bestScore) {
                    bestScore = score
                    bestCut = midY
                }
            }
            if (next.bottom > runningMaxBottom) runningMaxBottom = next.bottom
        }
        return bestCut
    }

    private fun findBestVerticalCut(
        bubbles: List<ReaderMergedBubble>,
        region: Box,
        grid: LumaGrid?,
    ): Int? {
        val sorted = bubbles.sortedBy { it.left }
        var runningMaxRight = sorted[0].right
        var bestCut: Int? = null
        var bestScore = -1f

        val minGapPx = max(16, (region.width * 0.03f).toInt())

        for (i in 1 until sorted.size) {
            val next = sorted[i]
            val gap = next.left - runningMaxRight
            if (gap >= minGapPx) {
                val midX = (runningMaxRight + next.left) / 2
                val pixelBonus = if (grid != null && hasVerticalPixelGutter(grid, region, runningMaxRight, next.left)) {
                    2.5f
                } else {
                    1.0f
                }
                val score = gap * pixelBonus
                if (score > bestScore) {
                    bestScore = score
                    bestCut = midX
                }
            }
            if (next.right > runningMaxRight) runningMaxRight = next.right
        }
        return bestCut
    }

    private fun hasHorizontalPixelGutter(grid: LumaGrid, region: Box, yStart: Int, yEnd: Int): Boolean {
        val gxStart = (region.left * grid.gw / grid.imgW).coerceIn(0, grid.gw - 1)
        val gxEnd = (region.right * grid.gw / grid.imgW).coerceIn(gxStart + 1, grid.gw)
        val gyStart = (yStart * grid.gh / grid.imgH).coerceIn(0, grid.gh - 1)
        val gyEnd = (yEnd * grid.gh / grid.imgH).coerceIn(gyStart, grid.gh - 1)
        for (gy in gyStart..gyEnd) {
            if (grid.isHorizontalGutterRow(gy, gxStart, gxEnd)) return true
        }
        return false
    }

    private fun hasVerticalPixelGutter(grid: LumaGrid, region: Box, xStart: Int, xEnd: Int): Boolean {
        val gyStart = (region.top * grid.gh / grid.imgH).coerceIn(0, grid.gh - 1)
        val gyEnd = (region.bottom * grid.gh / grid.imgH).coerceIn(gyStart + 1, grid.gh)
        val gxStart = (xStart * grid.gw / grid.imgW).coerceIn(0, grid.gw - 1)
        val gxEnd = (xEnd * grid.gw / grid.imgW).coerceIn(gxStart, grid.gw - 1)
        for (gx in gxStart..gxEnd) {
            if (grid.isVerticalGutterCol(gx, gyStart, gyEnd)) return true
        }
        return false
    }
}
