package eu.kanade.tachiyomi.ui.reader.translate

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class GlossaryBackupBundle(
    val version: Int = 1,
    val globalGlossary: String = "",
    val mangaGlossaries: Map<String, String> = emptyMap(),
)

/**
 * Parses global + per-manga glossaries (including pipe-separated aliases like "五条悟|五条先生=Gojo"),
 * enforces character/term names across every translation engine via sentinel token locking, and
 * supports JSON backup/restore.
 */
object ReaderGlossaryProcessor {

    data class GlossaryEntry(
        val source: String,
        val target: String,
    )

    data class LockedBatch(
        val texts: List<String>,
        val tokens: Map<Int, String>,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val ENTRY_SPLIT_REGEX = Regex("[\\r\\n,;]+")
    private val PAIR_SPLIT_REGEX = Regex("\\s*(?:=>|->|=|:|＝|：)\\s*")
    private val TOKEN_RESTORE_REGEX = Regex("(?i)\\bZ\\s*X\\s*Q\\s*(\\d+)\\s*K\\b")

    private val DEFAULT_JP_HONORIFICS = listOf(
        GlossaryEntry("お兄ちゃん", "Onii-chan"),
        GlossaryEntry("お姉ちゃん", "Onee-chan"),
        GlossaryEntry("お兄様", "Onii-sama"),
        GlossaryEntry("お姉様", "Onee-sama"),
        GlossaryEntry("先輩", "Senpai"),
        GlossaryEntry("後輩", "Kouhai"),
    )

    /**
     * Merges [globalGlossary] and [mangaGlossary], giving [mangaGlossary] priority on duplicate keys.
     * Supports pipe-separated aliases ("五条悟|五条先生=Gojo") and sorts longest-source-first.
     */
    fun parseEntries(
        globalGlossary: String,
        mangaGlossary: String,
        includeHonorificDefaults: Boolean = false,
    ): List<GlossaryEntry> {
        val merged = LinkedHashMap<String, String>()
        if (includeHonorificDefaults) {
            DEFAULT_JP_HONORIFICS.forEach { merged[it.source] = it.target }
        }
        parseRaw(globalGlossary).forEach { merged[it.source] = it.target }
        parseRaw(mangaGlossary).forEach { merged[it.source] = it.target }
        return merged.entries
            .map { GlossaryEntry(it.key, it.value) }
            .sortedByDescending { it.source.length }
    }

    private fun parseRaw(raw: String): List<GlossaryEntry> {
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<GlossaryEntry>()
        for (chunk in raw.split(ENTRY_SPLIT_REGEX)) {
            val trimmed = chunk.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = trimmed.split(PAIR_SPLIT_REGEX, limit = 2)
            if (parts.size != 2) continue
            val dst = parts[1].trim()
            if (dst.isEmpty()) continue
            for (alias in parts[0].split('|')) {
                val src = alias.trim()
                if (src.isNotEmpty()) out.add(GlossaryEntry(src, dst))
            }
        }
        return out
    }

    /**
     * Substitutes exact glossary terms with opaque ASCII tokens before sending text to
     * non-LLM engines so names like "五条悟" aren't translated literally.
     */
    fun lockTerms(texts: List<String>, entries: List<GlossaryEntry>): LockedBatch {
        if (entries.isEmpty() || texts.isEmpty()) return LockedBatch(texts, emptyMap())

        val tokenToTarget = LinkedHashMap<Int, String>()
        val targetToId = LinkedHashMap<String, Int>()
        var nextId = 0

        val locked = texts.map { original ->
            var current = original
            for (entry in entries) {
                if (current.contains(entry.source)) {
                    val id = targetToId.getOrPut(entry.target) {
                        val assigned = nextId++
                        tokenToTarget[assigned] = entry.target
                        assigned
                    }
                    current = current.replace(entry.source, " ZXQ${id}K ")
                }
            }
            current.replace(Regex("\\s{2,}"), " ").trim()
        }
        return LockedBatch(locked, tokenToTarget)
    }

    /**
     * Restores locked glossary tokens (tolerating casing or stray spaces injected by MT engines)
     * and cleans up any unreplaced exact source terms.
     */
    fun restoreTerms(
        translatedTexts: List<String>,
        lockedBatch: LockedBatch,
        entries: List<GlossaryEntry> = emptyList(),
    ): List<String> {
        if (lockedBatch.tokens.isEmpty() && entries.isEmpty()) return translatedTexts
        return translatedTexts.map { line ->
            var restored = if (lockedBatch.tokens.isNotEmpty()) {
                TOKEN_RESTORE_REGEX.replace(line) { match ->
                    val id = match.groupValues[1].toIntOrNull()
                    if (id != null && lockedBatch.tokens.containsKey(id)) {
                        lockedBatch.tokens.getValue(id)
                    } else {
                        match.value
                    }
                }
            } else {
                line
            }
            for (entry in entries) {
                if (restored.contains(entry.source)) {
                    restored = restored.replace(entry.source, entry.target)
                }
            }
            restored.replace(Regex("\\s+([,.!?;:])"), "$1")
                .replace(Regex("\\s{2,}"), " ")
                .trim()
        }
    }

    fun formatForPrompt(entries: List<GlossaryEntry>): String {
        if (entries.isEmpty()) return ""
        return entries.take(40).joinToString(", ") { "${it.source}=${it.target}" }
    }

    fun readMangaGlossary(jsonRaw: String, mangaId: Long): String {
        if (mangaId <= 0L || jsonRaw.isBlank()) return ""
        return runCatching {
            val map = json.decodeFromString<Map<String, String>>(jsonRaw)
            map[mangaId.toString()].orEmpty()
        }.getOrDefault("")
    }

    fun writeMangaGlossary(jsonRaw: String, mangaId: Long, value: String): String {
        if (mangaId <= 0L) return jsonRaw
        val current = runCatching {
            json.decodeFromString<Map<String, String>>(jsonRaw.ifBlank { "{}" })
        }.getOrDefault(emptyMap()).toMutableMap()
        val key = mangaId.toString()
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            current.remove(key)
        } else {
            current[key] = trimmed
        }
        return json.encodeToString(current)
    }

    fun exportBackupJson(globalGlossary: String, mangaGlossariesJson: String): String {
        val map = runCatching {
            json.decodeFromString<Map<String, String>>(mangaGlossariesJson.ifBlank { "{}" })
        }.getOrDefault(emptyMap())
        return json.encodeToString(GlossaryBackupBundle(1, globalGlossary, map))
    }

    fun importBackupJson(rawBackup: String): GlossaryBackupBundle? = runCatching {
        json.decodeFromString<GlossaryBackupBundle>(rawBackup)
    }.getOrNull()
}
