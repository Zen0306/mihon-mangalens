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
    AUTO("auto", "Auto (JP/KR/ZH/EN)", "AUTO", verticalPriority = false, rightToLeft = false),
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
    val requiresUserApiKey: Boolean,
    val supportsVision: Boolean,
    val usesCustomEndpoint: Boolean = false,
) {
    FREE_ONLINE("google_free", "Free Online", requiresUserApiKey = false, supportsVision = false),
    OFFLINE_MLKIT("mlkit_offline", "Offline ML Kit", requiresUserApiKey = false, supportsVision = false),
    GEMINI("gemini", "Gemini Flash", requiresUserApiKey = true, supportsVision = true),
    OPENAI("openai", "OpenAI-Compat", requiresUserApiKey = true, supportsVision = true, usesCustomEndpoint = true),
    LOCAL_OLLAMA(
        "ollama_local",
        "Local LLM (LAN)",
        requiresUserApiKey = false,
        supportsVision = true,
        usesCustomEndpoint = true,
    ),
    DEEPL("deepl", "DeepL", requiresUserApiKey = true, supportsVision = false, usesCustomEndpoint = true),
    ;

    companion object {
        fun fromId(id: String?): TranslateEngine =
            entries.firstOrNull { it.id == id } ?: FREE_ONLINE
    }
}

enum class TranslateHonorificMode(
    val id: String,
    val label: String,
    val promptRule: String,
) {
    KEEP("keep", "Keep (-san/-kun)", "Preserve Japanese honorifics (-san, -kun, -chan, -sama, -sensei, senpai)."),
    NATURALIZE(
        "naturalize",
        "Drop / Natural",
        "Adapt or omit honorifics naturally for fluent target-language dialogue.",
    ),
    LITERAL("literal", "Literal", "Stay close to the original wording and nuance with minimal localization."),
    ;

    companion object {
        fun fromId(id: String?): TranslateHonorificMode =
            entries.firstOrNull { it.id == id } ?: KEEP
    }
}

enum class TranslateTonePreset(
    val id: String,
    val label: String,
    val promptRule: String,
) {
    NATURAL("natural", "Natural", "Use crisp, natural comic-book speech matching each character's mood."),
    SHONEN("shonen", "Shonen / Punchy", "Keep action dialogue energetic, punchy, and dramatic like battle shonen."),
    SLICE_OF_LIFE("slice", "Slice-of-Life", "Keep dialogue warm, casual, and conversational."),
    FORMAL("formal", "Historical / Formal", "Use elevated, period-appropriate formal phrasing when fitting."),
    WUXIA("wuxia", "Wuxia / Fantasy", "Use martial-arts / cultivation terminology cleanly (sects, qi, seniors)."),
    ;

    companion object {
        fun fromId(id: String?): TranslateTonePreset =
            entries.firstOrNull { it.id == id } ?: NATURAL
    }
}

enum class TranslateSfxMode(
    val id: String,
    val label: String,
) {
    SKIP("skip", "Skip SFX"),
    DICTIONARY("dict", "SFX Dictionary"),
    TRANSLATE("translate", "Translate All"),
    ;

    companion object {
        fun fromId(id: String?): TranslateSfxMode =
            entries.firstOrNull { it.id == id } ?: DICTIONARY
    }
}

enum class TranslateFontStyle(
    val id: String,
    val label: String,
) {
    BALSAMIQ("balsamiq", "Balsamiq Comic"),
    COMIC_NEUE("comic_neue", "Comic Neue"),
    CLEAN_SANS("sans", "Clean Sans"),
    CUSTOM("custom", "Custom Font"),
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
    val mangaGlossary: String = "",
    val honorificMode: TranslateHonorificMode = TranslateHonorificMode.KEEP,
    val tonePreset: TranslateTonePreset = TranslateTonePreset.NATURAL,
    val sfxMode: TranslateSfxMode = TranslateSfxMode.DICTIONARY,
    val visionMode: Boolean = false,
    val hybridVision: Boolean = true,
    val wifiOnlyPreload: Boolean = false,
    val cacheMaxMb: Int = 160,
    val mangaId: Long = 0L,
) {
    val effectiveVisionMode: Boolean
        get() = visionMode &&
            engine.supportsVision &&
            (!engine.requiresUserApiKey || apiKey.isNotBlank())

    fun cacheFingerprint(): String = buildString {
        append("v6_")
        append(sourceLang.code).append('_')
        append(targetLang.code).append('_')
        append(engine.id).append('_')
        append(fontStyle.id).append('_')
        append(if (filterFurigana) '1' else '0')
        append(if (filterSfx) '1' else '0')
        append(if (smallTextBoost) '1' else '0')
        append(if (allCaps) '1' else '0')
        append(if (effectiveVisionMode) '1' else '0')
        append(if (hybridVision) '1' else '0')
        append('_').append(honorificMode.id)
        append('_').append(tonePreset.id)
        append('_').append(sfxMode.id)
        append('_').append(fontScalePercent)
        append('_').append(apiModel.hashCode())
        append('_').append(glossary.hashCode())
        append('_').append(mangaGlossary.hashCode())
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
    val isSfx: Boolean = false,
    val fontScalePercent: Int = 100,
    val styleOverride: String = "auto",
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}
