package eu.kanade.tachiyomi.ui.reader.translate

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Post-OCR cleanup and speech-bubble grouping tailored for vertical Japanese/Chinese manga
 * and horizontal Korean/Latin webtoons.
 */
object ReaderBubbleMerger {

    private val NOISE_ONLY_REGEX = Regex("^[\\s\\p{Punct}・ー〜～…！？。、「」『』（）()\\[\\]{}|/\\\\_\\-=+*~`'\"]+$")
    private val KANA_ONLY_REGEX = Regex("^[\\u3040-\\u309F\\u30A0-\\u30FFー・]+$")
    private val KATAKANA_SFX_REGEX = Regex("^[\\u30A0-\\u30FFーッっ!?！？・]{2,8}$")
    private val REPEATED_CHAR_SFX_REGEX = Regex("^(.)\\1{2,}[!?！？ー]*$")
    private val REPEATED_PAIR_SFX_REGEX = Regex("^(.{2})\\1+[!?！？ー]*$")
    private val KANA_PROLONGED_MISREAD =
        Regex("([\\u3041-\\u3096\\u30A1-\\u30FA])[|｜丨Il1]([\\u3041-\\u3096\\u30A1-\\u30FAーっッ!?！？。、…]|$)")
    private val EDGE_BORDER_BARS = Regex("^[|｜丨]+|[|｜丨]+$")
    private val CJK_SPACE_BETWEEN =
        Regex("([\\u3040-\\u30FF\\u4E00-\\u9FFF])\\s+([\\u3040-\\u30FF\\u4E00-\\u9FFF])")
    private val MULTI_DOT = Regex("[・。\\.]{3,}")
    private val ARTWORK_HALLUCINATION_REGEX = Regex("^[Il1|0OoTtXxVv+\\-=_/\\\\一二三丨口十人]$")

    fun cleanText(raw: String, sourceLang: TranslateSourceLang): String {
        var text = raw
            .replace('\u3000', ' ')
            .replace('\uFF5C', '|')
            .replace('\uFE19', '…')
            .replace('\u22EE', '…')
            .trim()
        if (text.isEmpty()) return text

        when (sourceLang) {
            TranslateSourceLang.JAPANESE -> {
                text = EDGE_BORDER_BARS.replace(text, "").trim()
                repeat(2) {
                    text = KANA_PROLONGED_MISREAD.replace(text) { m ->
                        "${m.groupValues[1]}ー${m.groupValues[2]}"
                    }
                }
                repeat(2) {
                    text = CJK_SPACE_BETWEEN.replace(text, "$1$2")
                }
                text = MULTI_DOT.replace(text, "…")
            }
            TranslateSourceLang.CHINESE -> {
                text = EDGE_BORDER_BARS.replace(text, "").trim()
                repeat(2) {
                    text = CJK_SPACE_BETWEEN.replace(text, "$1$2")
                }
            }
            else -> {
                text = text.replace(Regex("\\s+"), " ")
            }
        }
        return text.trim()
    }

    fun merge(
        rawElements: List<ReaderOcrElement>,
        sourceLang: TranslateSourceLang,
        imageWidth: Int,
        imageHeight: Int,
        filterFurigana: Boolean,
        filterSfx: Boolean,
        sfxMode: TranslateSfxMode = if (filterSfx) TranslateSfxMode.SKIP else TranslateSfxMode.TRANSLATE,
    ): List<ReaderMergedBubble> {
        var cleaned = rawElements
            .map { it.copy(text = it.text.trim()) }
            .filter { el ->
                el.text.isNotEmpty() &&
                    el.width >= 5 &&
                    el.height >= 5 &&
                    !(el.text.length <= 2 && NOISE_ONLY_REGEX.matches(el.text))
            }

        if (cleaned.isEmpty()) return emptyList()

        if (filterFurigana && sourceLang == TranslateSourceLang.JAPANESE) {
            cleaned = stripFurigana(cleaned)
        }
        if (cleaned.isEmpty()) return emptyList()

        val isDoubleSpread = sourceLang.rightToLeft && imageWidth > imageHeight * 1.15f
        val spineX = imageWidth / 2
        val maxClusterWidth = (imageWidth * (if (isDoubleSpread) 0.28f else 0.40f)).toInt()
        val maxClusterHeight = (imageHeight * 0.34f).toInt()

        val n = cleaned.size
        val parent = IntArray(n) { it }
        val cLeft = IntArray(n) { cleaned[it].left }
        val cTop = IntArray(n) { cleaned[it].top }
        val cRight = IntArray(n) { cleaned[it].right }
        val cBottom = IntArray(n) { cleaned[it].bottom }

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun tryUnion(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra == rb) return
            val nl = min(cLeft[ra], cLeft[rb])
            val nt = min(cTop[ra], cTop[rb])
            val nr = max(cRight[ra], cRight[rb])
            val nb = max(cBottom[ra], cBottom[rb])
            if ((nr - nl) > maxClusterWidth || (nb - nt) > maxClusterHeight) return
            parent[ra] = rb
            cLeft[rb] = nl
            cTop[rb] = nt
            cRight[rb] = nr
            cBottom[rb] = nb
        }

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (shouldMerge(cleaned[i], cleaned[j], sourceLang, isDoubleSpread, spineX)) {
                    tryUnion(i, j)
                }
            }
        }

        val groups = LinkedHashMap<Int, MutableList<ReaderOcrElement>>()
        for (i in 0 until n) {
            groups.getOrPut(find(i)) { mutableListOf() }.add(cleaned[i])
        }

        val joinWithSpace = sourceLang == TranslateSourceLang.KOREAN || sourceLang == TranslateSourceLang.AUTO
        val merged = groups.values.mapNotNull { group ->
            val bubble = buildMergedBubble(group, sourceLang, joinWithSpace) ?: return@mapNotNull null
            if (group.size == 1 && isLikelyArtworkHallucination(bubble.text)) return@mapNotNull null
            val detectedSfx = isLikelySfx(bubble, sourceLang) ||
                ReaderSfxDictionary.lookup(bubble.text, sourceLang) != null
            when (sfxMode) {
                TranslateSfxMode.SKIP -> if (detectedSfx) null else bubble
                TranslateSfxMode.DICTIONARY -> {
                    if (detectedSfx) {
                        val hasDictHit = ReaderSfxDictionary.lookup(bubble.text, sourceLang) != null
                        if (hasDictHit) bubble.copy(isSfx = true) else null
                    } else {
                        bubble
                    }
                }
                TranslateSfxMode.TRANSLATE -> bubble.copy(isSfx = detectedSfx)
            }
        }

        return merged.sortedWith(
            when {
                isDoubleSpread -> {
                    compareByDescending<ReaderMergedBubble> { ((it.left + it.right) / 2) >= spineX }
                        .thenBy { it.top / max(1, imageHeight / 6) }
                        .thenByDescending { it.right }
                }
                sourceLang.rightToLeft -> {
                    compareBy<ReaderMergedBubble> { it.top / max(1, imageHeight / 6) }.thenByDescending { it.right }
                }
                else -> {
                    compareBy<ReaderMergedBubble> { it.top }.thenBy { it.left }
                }
            },
        )
    }

    /**
     * Strips narrow right-hugging ruby furigana while keeping detached side-comments intact.
     */
    private fun stripFurigana(elements: List<ReaderOcrElement>): List<ReaderOcrElement> {
        if (elements.size < 2) return elements
        return elements.filterIndexed { idx, candidate ->
            if (!candidate.isVertical || !KANA_ONLY_REGEX.matches(candidate.text)) {
                return@filterIndexed true
            }
            val isRuby = elements.indices.any { otherIdx ->
                if (otherIdx == idx) return@any false
                val main = elements[otherIdx]
                if (!main.isVertical) return@any false

                val narrower = candidate.width <= main.width * 0.44f
                val rightOfMain = candidate.left >= main.right - main.width * 0.25f
                val hGap = horizontalGap(candidate, main)
                val yOverlap = overlapLength(candidate.top, candidate.bottom, main.top, main.bottom)
                narrower && rightOfMain && hGap <= max(main.width * 0.45f, 8f) && yOverlap >= candidate.height * 0.55f
            }
            !isRuby
        }
    }

    private fun isLikelyArtworkHallucination(text: String): Boolean {
        val t = text.trim()
        return t.length == 1 && ARTWORK_HALLUCINATION_REGEX.matches(t)
    }

    private fun isLikelySfx(bubble: ReaderMergedBubble, sourceLang: TranslateSourceLang): Boolean {
        val t = bubble.text.replace(" ", "")
        if (t.length <= 1) return false
        if (REPEATED_CHAR_SFX_REGEX.matches(t) || REPEATED_PAIR_SFX_REGEX.matches(t)) return true
        if (sourceLang == TranslateSourceLang.JAPANESE && KATAKANA_SFX_REGEX.matches(t) && t.length <= 5) {
            val approxChar = max(bubble.width, bubble.height).toFloat() / max(1, t.length)
            if (approxChar >= 48f) return true
        }
        return false
    }

    private fun shouldMerge(
        a: ReaderOcrElement,
        b: ReaderOcrElement,
        sourceLang: TranslateSourceLang,
        isDoubleSpread: Boolean,
        spineX: Int,
    ): Boolean {
        if (isDoubleSpread && (a.centerX >= spineX) != (b.centerX >= spineX)) return false

        val hGap = horizontalGap(a, b)
        val vGap = verticalGap(a, b)
        val clearlyHorizontal = (a.width > a.height * 1.6f) && (b.width > b.height * 1.6f)
        val verticalMode = (a.isVertical && b.isVertical) || (sourceLang.verticalPriority && !clearlyHorizontal)

        return if (verticalMode) {
            val sizeRatio = max(a.width, b.width).toFloat() / min(a.width, b.width).coerceAtLeast(1)
            if (sizeRatio > 2.2f) return false

            val avgW = (a.width + b.width) / 2f
            val yOverlap = overlapLength(a.top, a.bottom, b.top, b.bottom)
            val closeH = hGap <= max(avgW * 1.18f, 14f) && yOverlap >= min(a.height, b.height) * 0.25f

            val xOverlap = overlapLength(a.left, a.right, b.left, b.right)
            val sameCol = xOverlap >= min(a.width, b.width) * 0.45f && vGap <= max(avgW * 1.15f, 14f)
            closeH || sameCol
        } else {
            val sizeRatio = max(a.height, b.height).toFloat() / min(a.height, b.height).coerceAtLeast(1)
            if (sizeRatio > 2.2f) return false

            val avgH = (a.height + b.height) / 2f
            val xOverlap = overlapLength(a.left, a.right, b.left, b.right)
            val closeV = vGap <= max(avgH * 0.95f, 12f) &&
                (
                    xOverlap >= min(
                        a.width,
                        b.width,
                    ) * 0.3f || abs(a.centerX - b.centerX) <= max(a.width, b.width) * 0.45f
                    )

            val yOverlap = overlapLength(a.top, a.bottom, b.top, b.bottom)
            val sameRow = yOverlap >= min(a.height, b.height) * 0.5f && hGap <= max(avgH * 1.15f, 14f)
            closeV || sameRow
        }
    }

    private fun buildMergedBubble(
        group: List<ReaderOcrElement>,
        sourceLang: TranslateSourceLang,
        joinWithSpace: Boolean,
    ): ReaderMergedBubble? {
        if (group.isEmpty()) return null
        val clearlyHorizontalCount = group.count { it.width > it.height * 1.6f }
        val verticalVotes = group.count { it.isVertical }
        val isVertical = when {
            sourceLang.verticalPriority -> clearlyHorizontalCount * 2 < group.size
            else -> verticalVotes * 2 >= group.size && verticalVotes > 0
        }

        val ordered = if (isVertical) {
            val avgColW = group.map { it.width }.average().toFloat().coerceAtLeast(10f)
            val tol = max(avgColW * 0.58f, 12f)
            val columns = mutableListOf<MutableList<ReaderOcrElement>>()
            for (el in group.sortedByDescending { it.centerX }) {
                val col = columns.firstOrNull { c ->
                    abs(el.centerX - c.map { it.centerX }.average().toFloat()) <= tol
                }
                if (col != null) col.add(el) else columns.add(mutableListOf(el))
            }
            columns
                .sortedByDescending { c -> c.map { it.centerX }.average() }
                .flatMap { c -> c.sortedBy { it.top } }
        } else {
            val avgRowH = group.map { it.height }.average().toFloat().coerceAtLeast(10f)
            val tol = max(avgRowH * 0.58f, 10f)
            val rows = mutableListOf<MutableList<ReaderOcrElement>>()
            for (el in group.sortedBy { it.centerY }) {
                val row = rows.firstOrNull { r ->
                    abs(el.centerY - r.map { it.centerY }.average().toFloat()) <= tol
                }
                if (row != null) row.add(el) else rows.add(mutableListOf(el))
            }
            rows
                .sortedBy { r -> r.map { it.centerY }.average() }
                .flatMap { r -> r.sortedBy { it.left } }
        }

        val sep = if (joinWithSpace) " " else ""
        val mergedText = cleanText(ordered.joinToString(sep) { it.text }, sourceLang)
        if (mergedText.isEmpty()) return null

        return ReaderMergedBubble(
            text = mergedText,
            left = group.minOf { it.left },
            top = group.minOf { it.top },
            right = group.maxOf { it.right },
            bottom = group.maxOf { it.bottom },
            isVerticalOrigin = isVertical,
        )
    }

    private fun horizontalGap(a: ReaderOcrElement, b: ReaderOcrElement): Int =
        max(0, max(a.left - b.right, b.left - a.right))

    private fun verticalGap(a: ReaderOcrElement, b: ReaderOcrElement): Int =
        max(0, max(a.top - b.bottom, b.top - a.bottom))

    private fun overlapLength(aStart: Int, aEnd: Int, bStart: Int, bEnd: Int): Int =
        max(0, min(aEnd, bEnd) - max(aStart, bStart))
}
