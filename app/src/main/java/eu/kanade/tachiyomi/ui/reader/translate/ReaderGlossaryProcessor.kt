package eu.kanade.tachiyomi.ui.reader.translate

import kotlinx.serialization.json.Json

/**
 * Parses global + per-manga glossaries and enforces character/term names across every
 * translation engine—including Free Online and Offline ML Kit—via sentinel token locking.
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
     * When [includeHonorificDefaults] is true, adds common Japanese manga titles at lowest priority
     * so even Free Online preserves them unless overridden by the user.
     * Results are sorted longest-source-first so full names lock before partial matches.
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
        return raw.split(ENTRY_SPLIT_REGEX).mapNotNull { chunk ->
            val trimmed = chunk.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@mapNotNull null
            val parts = trimmed.split(PAIR_SPLIT_REGEX, limit = 2)
            if (parts.size != 2) return@mapNotNull null
            val src = parts[0].trim()
            val dst = parts[1].trim()
            if (src.isEmpty() || dst.isEmpty()) null else GlossaryEntry(src, dst)
        }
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
        return entries.take(36).joinToString(", ") { "${it.source}=${it.target}" }
    }

    fun readMangaGlossary(json: String, mangaId: Long): String {
        if (mangaId <= 0L || json.isBlank()) return ""
        return runCatching {
            val map = kotlinx.serialization.json.Json.decodeFromString<Map<String, String>>(json)
            map[mangaId.toString()].orEmpty()
        }.getOrDefault("")
    }

    fun writeMangaGlossary(json: String, mangaId: Long, value: String): String {
        if (mangaId <= 0L) return json
        val current = runCatching {
            kotlinx.serialization.json.Json.decodeFromString<Map<String, String>>(json.ifBlank { "{}" })
        }.getOrDefault(emptyMap()).toMutableMap()
        val key = mangaId.toString()
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            current.remove(key)
        } else {
            current[key] = trimmed
        }
        return kotlinx.serialization.json.Json.encodeToString(current)
    }
}
