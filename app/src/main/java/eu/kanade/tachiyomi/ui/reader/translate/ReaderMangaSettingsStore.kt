package eu.kanade.tachiyomi.ui.reader.translate

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class MangaTranslateOverride(
    val enabled: Boolean? = null,
    val sourceLangCode: String? = null,
    val tonePresetId: String? = null,
    val sfxModeId: String? = null,
    val fontStyleId: String? = null,
    val allCaps: Boolean? = null,
) {
    fun isEmpty(): Boolean =
        enabled == null &&
            sourceLangCode == null &&
            tonePresetId == null &&
            sfxModeId == null &&
            fontStyleId == null &&
            allCaps == null
}

/**
 * Pure-Kotlin JSON store for per-manga auto-translate profiles (ON/OFF, source language,
 * dialogue tone, SFX mode, comic font, and ALL-CAPS preference).
 */
object ReaderMangaSettingsStore {

    private val json = Json { ignoreUnknownKeys = true }

    fun read(rawJson: String, mangaId: Long): MangaTranslateOverride? {
        if (mangaId <= 0L || rawJson.isBlank()) return null
        return runCatching {
            val map = json.decodeFromString<Map<String, MangaTranslateOverride>>(rawJson)
            map[mangaId.toString()]
        }.getOrNull()
    }

    fun write(rawJson: String, mangaId: Long, update: (MangaTranslateOverride) -> MangaTranslateOverride): String {
        if (mangaId <= 0L) return rawJson
        val map = runCatching {
            json.decodeFromString<Map<String, MangaTranslateOverride>>(rawJson.ifBlank { "{}" })
        }.getOrDefault(emptyMap()).toMutableMap()

        val key = mangaId.toString()
        val next = update(map[key] ?: MangaTranslateOverride())
        if (next.isEmpty()) {
            map.remove(key)
        } else {
            map[key] = next
        }
        return json.encodeToString(map)
    }

    fun resolveEnabled(
        perMangaMode: Boolean,
        globalEnabled: Boolean,
        rawJson: String,
        mangaId: Long,
    ): Boolean {
        if (!perMangaMode || mangaId <= 0L) return globalEnabled
        return read(rawJson, mangaId)?.enabled ?: globalEnabled
    }

    fun resolveSourceLang(
        perMangaMode: Boolean,
        globalSourceCode: String,
        rawJson: String,
        mangaId: Long,
    ): TranslateSourceLang {
        val code = if (perMangaMode && mangaId > 0L) {
            read(rawJson, mangaId)?.sourceLangCode ?: globalSourceCode
        } else {
            globalSourceCode
        }
        return TranslateSourceLang.fromCode(code)
    }

    fun resolveTonePreset(
        perMangaMode: Boolean,
        globalToneId: String,
        rawJson: String,
        mangaId: Long,
    ): TranslateTonePreset {
        val id = if (perMangaMode && mangaId > 0L) {
            read(rawJson, mangaId)?.tonePresetId ?: globalToneId
        } else {
            globalToneId
        }
        return TranslateTonePreset.fromId(id)
    }

    fun resolveSfxMode(
        perMangaMode: Boolean,
        globalSfxModeId: String,
        rawJson: String,
        mangaId: Long,
    ): TranslateSfxMode {
        val id = if (perMangaMode && mangaId > 0L) {
            read(rawJson, mangaId)?.sfxModeId ?: globalSfxModeId
        } else {
            globalSfxModeId
        }
        return TranslateSfxMode.fromId(id)
    }

    fun resolveFontStyle(
        perMangaMode: Boolean,
        globalFontId: String,
        rawJson: String,
        mangaId: Long,
    ): TranslateFontStyle {
        val id = if (perMangaMode && mangaId > 0L) {
            read(rawJson, mangaId)?.fontStyleId ?: globalFontId
        } else {
            globalFontId
        }
        return TranslateFontStyle.fromId(id)
    }

    fun resolveAllCaps(
        perMangaMode: Boolean,
        globalAllCaps: Boolean,
        rawJson: String,
        mangaId: Long,
    ): Boolean {
        if (!perMangaMode || mangaId <= 0L) return globalAllCaps
        return read(rawJson, mangaId)?.allCaps ?: globalAllCaps
    }
}
