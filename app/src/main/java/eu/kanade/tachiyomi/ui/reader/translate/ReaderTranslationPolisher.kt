package eu.kanade.tachiyomi.ui.reader.translate

/**
 * Post-translation comic dialogue polisher, multi-page script vote tracker, and OCR garble detector.
 */
object ReaderTranslationPolisher {

    private val MULTI_ELLIPSIS = Regex("(?:\\.{2,}|。{2,}|・{3,}|…{2,})")
    private val SPACE_BEFORE_PUNCT = Regex("\\s+([,.;:!?…])")
    private val SPACE_BETWEEN_BANG_QUEST = Regex("([!?])\\s+([!?])")
    private val EXCESS_PUNCT = Regex("([!?])\\1{3,}")
    private val OPEN_PAREN_SPACE = Regex("([(\\[])\\s+")
    private val CLOSE_PAREN_SPACE = Regex("\\s+([)\\]])")
    private val STANDALONE_LOWER_I = Regex("(?<=^|[\\s(\"'—…])i(?=$|[\\s,.!?;:'\"—…)\\]])")
    private val SENTENCE_START_LOWER = Regex("(^|[.!?…]\\s+)([a-z])")
    private val LEADING_JUNK = Regex("^[,;:]+\\s*")
    private val MULTI_SPACE = Regex("\\s{2,}")

    fun polish(text: String, targetLang: TranslateTargetLang): String {
        var out = text.trim()
        if (out.isEmpty()) return out

        // Normalize fullwidth CJK quotes/punctuation leaked from raw MT
        out = out
            .replace('！', '!')
            .replace('？', '?')
            .replace('，', ',')
            .replace('：', ':')
            .replace('；', ';')
            .replace('（', '(')
            .replace('）', ')')
            .replace('「', '"')
            .replace('」', '"')
            .replace('『', '"')
            .replace('』', '"')
            .replace("….", "…")
            .replace(".…", "…")

        out = MULTI_ELLIPSIS.replace(out, "…")
        out = SPACE_BEFORE_PUNCT.replace(out, "$1")
        repeat(2) {
            out = SPACE_BETWEEN_BANG_QUEST.replace(out, "$1$2")
        }
        out = EXCESS_PUNCT.replace(out) { m -> m.groupValues[1].repeat(3) }
        out = OPEN_PAREN_SPACE.replace(out, "$1")
        out = CLOSE_PAREN_SPACE.replace(out, "$1")
        out = LEADING_JUNK.replace(out, "")
        out = MULTI_SPACE.replace(out, " ").trim()

        if (targetLang == TranslateTargetLang.ENGLISH) {
            out = STANDALONE_LOWER_I.replace(out, "I")
            out = SENTENCE_START_LOWER.replace(out) { m ->
                m.groupValues[1] + m.groupValues[2].uppercase()
            }
        }
        return out
    }

    /**
     * Infers the dominant script from OCR samples so AUTO source mode reliably picks
     * Japanese, Korean, Chinese, or Latin without manual switching.
     */
    fun detectScriptLanguage(texts: List<String>): TranslateSourceLang? {
        var hiraganaKatakana = 0
        var hangul = 0
        var hanzi = 0
        var latin = 0

        for (t in texts) {
            for (ch in t) {
                when (ch.code) {
                    in 0x3040..0x30FF, in 0x31F0..0x31FF -> hiraganaKatakana++
                    in 0xAC00..0xD7AF, in 0x1100..0x11FF, in 0x3130..0x318F -> hangul++
                    in 0x4E00..0x9FFF, in 0x3400..0x4DBF -> hanzi++
                    in 0x0041..0x005A, in 0x0061..0x007A -> latin++
                }
            }
        }

        val total = hiraganaKatakana + hangul + hanzi + latin
        if (total < 3) return null

        return when {
            hangul >= 3 && hangul >= hiraganaKatakana -> TranslateSourceLang.KOREAN
            hiraganaKatakana >= 2 -> TranslateSourceLang.JAPANESE
            hanzi >= 3 && hanzi >= latin -> TranslateSourceLang.CHINESE
            latin >= 4 -> TranslateSourceLang.AUTO
            else -> null
        }
    }

    /**
     * Counts meaningful script glyphs (Japanese/Korean/Chinese/Latin letters) to filter sparse covers/credits.
     */
    fun countScriptGlyphs(texts: List<String>): Int {
        var count = 0
        for (t in texts) {
            for (ch in t) {
                if (ch.code in 0x3040..0x30FF ||
                    ch.code in 0x4E00..0x9FFF ||
                    ch.code in 0xAC00..0xD7AF ||
                    ch.code in 0x0041..0x005A ||
                    ch.code in 0x0061..0x007A
                ) {
                    count++
                }
            }
        }
        return count
    }

    /**
     * Detects low-coherence OCR garble (mixed noise symbols / broken punctuation / stray digits on screentone)
     * so OCR can retry with rotation/contrast boost or escalate to Vision AI before sending gibberish to MT.
     */
    fun isLikelyGarbledOcr(text: String, sourceLang: TranslateSourceLang): Boolean {
        val compact = text.replace(Regex("\\s+"), "")
        if (compact.isEmpty()) return true
        if (compact.length == 1) return false

        var validExpected = 0
        var noiseSymbols = 0
        var digits = 0
        for (ch in compact) {
            val code = ch.code
            val isExpected = when (sourceLang) {
                TranslateSourceLang.JAPANESE ->
                    code in 0x3040..0x30FF || code in 0x4E00..0x9FFF || ch == 'ー'
                TranslateSourceLang.KOREAN ->
                    code in 0xAC00..0xD7AF || code in 0x3130..0x318F
                TranslateSourceLang.CHINESE ->
                    code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
                TranslateSourceLang.AUTO ->
                    code in 0x3040..0x30FF ||
                        code in 0x4E00..0x9FFF ||
                        code in 0xAC00..0xD7AF ||
                        ch.isLetter()
            }
            when {
                isExpected -> validExpected++
                ch.isDigit() -> digits++
                ch in "!?！？….,、。「」『』()（）~〜ー-'" -> {}
                else -> noiseSymbols++
            }
        }
        val n = compact.length
        if (validExpected == 0 && digits < n) return true
        if (noiseSymbols >= 2 && noiseSymbols.toFloat() / n >= 0.35f) return true
        if (sourceLang != TranslateSourceLang.AUTO && n >= 4 && validExpected.toFloat() / n < 0.38f) return true
        return false
    }

    /**
     * Multi-page language vote tracker preventing an English credits/cover page 1 from locking AUTO wrong.
     */
    class LanguageVoteTracker {
        private val votes = mutableMapOf<TranslateSourceLang, Int>()
        private var richPagesSeen = 0

        @Synchronized
        fun recordPage(lang: TranslateSourceLang?, glyphCount: Int): TranslateSourceLang? {
            if (lang == null || lang == TranslateSourceLang.AUTO) return lockedLanguage()
            // Require meaningful glyph density (skip tiny cover logos/page numbers)
            if (glyphCount < 8) return lockedLanguage()
            val weight = if (glyphCount >= 24) 2 else 1
            votes[lang] = (votes[lang] ?: 0) + weight
            richPagesSeen++
            return lockedLanguage()
        }

        @Synchronized
        fun lockedLanguage(): TranslateSourceLang? {
            val best = votes.maxByOrNull { it.value } ?: return null
            // Lock once we have >= 3 votes or >= 2 text-rich pages confirming the same script
            return if (best.value >= 3 || richPagesSeen >= 2) best.key else null
        }

        @Synchronized
        fun bestSoFar(): TranslateSourceLang? = votes.maxByOrNull { it.value }?.key
    }
}
