package eu.kanade.tachiyomi.ui.reader.translate

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class MangaTranslateOverride(
    val enabled: Boolean? = null,
    val sourceLangCode: String? = null,
)

/**
 * Pure-Kotlin JSON store for per-manga auto-translate overrides (enabled state and source language).
 * Lets Japanese raw manga stay auto-translated while English manga stay untouched automatically.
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
        if (next.enabled == null && next.sourceLangCode == null) {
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
}
