package eu.kanade.tachiyomi.ui.reader.translate

/**
 * Post-translation comic dialogue polisher and source-script detector.
 * Turns raw MT punctuation/spacing glitches into clean, natural manga lettering.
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
}
