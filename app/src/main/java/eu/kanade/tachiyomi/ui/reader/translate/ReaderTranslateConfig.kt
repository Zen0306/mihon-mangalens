package eu.kanade.tachiyomi.ui.reader.translate

enum class TranslateSourceLang(
    val code: String,
    val label: String,
    val shortBadge: String,
    val verticalPriority: Boolean,
    val rightToLeft: Boolean,
) {
    JAPANESE("ja", "Japanese", "JP", verticalPriority = true, rightToLeft = true),
    KOREAN("ko", "Korean", "KR", verticalPriority = false, rightToLeft = false),
    CHINESE("zh", "Chinese", "ZH", verticalPriority = true, rightToLeft = true),
    AUTO("auto", "Auto / Latin", "AUTO", verticalPriority = false, rightToLeft = false),
    ;

    companion object {
        fun fromCode(code: String?): TranslateSourceLang =
            entries.firstOrNull { it.code == code } ?: JAPANESE
    }
}

enum class TranslateTargetLang(
    val code: String,
    val label: String,
    val shortBadge: String,
) {
    ENGLISH("en", "English", "EN"),
    SPANISH("es", "Spanish", "ES"),
    FRENCH("fr", "French", "FR"),
    GERMAN("de", "German", "DE"),
    PORTUGUESE("pt", "Portuguese", "PT"),
    INDONESIAN("id", "Indonesian", "ID"),
    VIETNAMESE("vi", "Vietnamese", "VI"),
    THAI("th", "Thai", "TH"),
    ARABIC("ar", "Arabic", "AR"),
    RUSSIAN("ru", "Russian", "RU"),
    ;

    companion object {
        fun fromCode(code: String?): TranslateTargetLang =
            entries.firstOrNull { it.code == code } ?: ENGLISH
    }
}

enum class TranslateEngine(
    val id: String,
    val label: String,
) {
    FREE_ONLINE("google_free", "Free Online"),
    GEMINI("gemini", "Gemini Flash"),
    OPENAI("openai", "OpenAI-Compat"),
    DEEPL("deepl", "DeepL"),
    ;

    companion object {
        fun fromId(id: String?): TranslateEngine =
            entries.firstOrNull { it.id == id } ?: FREE_ONLINE
    }
}

enum class TranslateFontStyle(
    val id: String,
    val label: String,
) {
    BALSAMIQ("balsamiq", "Balsamiq Comic"),
    COMIC_NEUE("comic_neue", "Comic Neue"),
    CLEAN_SANS("sans", "Clean Sans"),
    ;

    companion object {
        fun fromId(id: String?): TranslateFontStyle =
            entries.firstOrNull { it.id == id } ?: BALSAMIQ
    }
}

data class ReaderTranslateConfig(
    val enabled: Boolean,
    val sourceLang: TranslateSourceLang,
    val targetLang: TranslateTargetLang,
    val engine: TranslateEngine,
    val fontStyle: TranslateFontStyle,
    val filterFurigana: Boolean,
    val filterSfx: Boolean,
    val smallTextBoost: Boolean,
    val allCaps: Boolean,
    val fontScalePercent: Int,
    val apiKey: String,
    val apiModel: String,
    val apiBaseUrl: String,
    val glossary: String,
) {
    fun cacheFingerprint(): String = buildString {
        append(sourceLang.code).append('_')
        append(targetLang.code).append('_')
        append(engine.id).append('_')
        append(fontStyle.id).append('_')
        append(if (filterFurigana) '1' else '0')
        append(if (filterSfx) '1' else '0')
        append(if (smallTextBoost) '1' else '0')
        append(if (allCaps) '1' else '0')
        append('_').append(fontScalePercent)
        append('_').append(apiModel.hashCode())
        append('_').append(glossary.hashCode())
    }
}

data class ReaderOcrElement(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val isVertical: Boolean get() = height > width * 1.25f
}

data class ReaderMergedBubble(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isVerticalOrigin: Boolean,
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}
