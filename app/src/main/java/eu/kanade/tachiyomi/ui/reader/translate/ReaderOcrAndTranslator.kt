package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.ArrayDeque
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Self-contained on-device Play Services ML Kit OCR + fast batch translator (Free Online,
 * Gemini Flash, OpenAI-Compatible, DeepL) with rolling chapter context and LRU cache.
 */
class ReaderOcrAndTranslator {

    private var activeOcrLang: TranslateSourceLang? = null
    private var recognizer: TextRecognizer? = null

    private val textCache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 1500
    }
    private val chapterContext = ArrayDeque<String>(8)

    @Synchronized
    private fun getRecognizer(lang: TranslateSourceLang): TextRecognizer {
        if (activeOcrLang == lang && recognizer != null) return recognizer!!
        recognizer?.close()
        val created = when (lang) {
            TranslateSourceLang.JAPANESE ->
                TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            TranslateSourceLang.KOREAN ->
                TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            TranslateSourceLang.CHINESE ->
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            TranslateSourceLang.AUTO ->
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
        activeOcrLang = lang
        recognizer = created
        return created
    }

    suspend fun recognizeBubbles(
        bitmap: Bitmap,
        config: ReaderTranslateConfig,
    ): List<ReaderMergedBubble> {
        val client = getRecognizer(config.sourceLang)
        val raw = recognizeTiled(client, bitmap)
        var merged = ReaderBubbleMerger.merge(
            rawElements = raw,
            sourceLang = config.sourceLang,
            imageWidth = bitmap.width,
            imageHeight = bitmap.height,
            filterFurigana = config.filterFurigana,
            filterSfx = config.filterSfx,
        )
        if (config.smallTextBoost && merged.isNotEmpty()) {
            merged = refineSmallBubbles(client, bitmap, merged, config)
        }
        return merged
    }

    private suspend fun recognizeTiled(client: TextRecognizer, bitmap: Bitmap): List<ReaderOcrElement> {
        val w = bitmap.width
        val h = bitmap.height

        if (h > w * 2.2f && h >= 2600) {
            val bandHeight = min(h, max(1650, (w * 1.9f).toInt()))
            val overlap = (bandHeight * 0.16f).toInt().coerceAtLeast(180)
            val step = (bandHeight - overlap).coerceAtLeast(400)
            var combined = emptyList<ReaderOcrElement>()
            var sY = 0
            var count = 0
            while (sY < h && count < 14) {
                val eY = min(h, sY + bandHeight)
                val tile = Bitmap.createBitmap(bitmap, 0, sY, w, (eY - sY).coerceAtLeast(32))
                val els = try {
                    runTile(client, tile, 0, sY)
                } finally {
                    tile.recycle()
                }
                combined = if (combined.isEmpty()) els else deduplicate(combined, els)
                if (eY >= h) break
                sY += step
                count++
            }
            return combined
        }

        if (h > w * 1.85f && h >= 1600) {
            val bands = listOf(
                0 to (h * 0.38f).toInt(),
                (h * 0.31f).toInt() to (h * 0.69f).toInt(),
                (h * 0.62f).toInt() to h,
            )
            var combined = emptyList<ReaderOcrElement>()
            for ((sY, eY) in bands) {
                val tile = Bitmap.createBitmap(bitmap, 0, sY, w, (eY - sY).coerceAtLeast(32))
                val els = try {
                    runTile(client, tile, 0, sY)
                } finally {
                    tile.recycle()
                }
                combined = if (combined.isEmpty()) els else deduplicate(combined, els)
            }
            return combined
        }

        if (h > w * 1.2f && h >= 1000) {
            val tEnd = (h * 0.55f).toInt()
            val bStart = (h * 0.45f).toInt()
            val top = Bitmap.createBitmap(bitmap, 0, 0, w, tEnd)
            val bot = Bitmap.createBitmap(bitmap, 0, bStart, w, h - bStart)
            return try {
                deduplicate(runTile(client, top, 0, 0), runTile(client, bot, 0, bStart))
            } finally {
                top.recycle()
                bot.recycle()
            }
        }

        if (w > h * 1.15f && w >= 1100) {
            val lEnd = (w * 0.55f).toInt()
            val rStart = (w * 0.45f).toInt()
            val left = Bitmap.createBitmap(bitmap, 0, 0, lEnd, h)
            val right = Bitmap.createBitmap(bitmap, rStart, 0, w - rStart, h)
            return try {
                deduplicate(runTile(client, left, 0, 0), runTile(client, right, rStart, 0))
            } finally {
                left.recycle()
                right.recycle()
            }
        }

        return runTile(client, bitmap, 0, 0)
    }

    private suspend fun refineSmallBubbles(
        client: TextRecognizer,
        bitmap: Bitmap,
        bubbles: List<ReaderMergedBubble>,
        config: ReaderTranslateConfig,
    ): List<ReaderMergedBubble> {
        var count = 0
        return bubbles.map { b ->
            val minDim = min(b.width, b.height)
            if ((minDim >= 92 && b.width >= 68 && b.height >= 68) || count >= 6) return@map b
            count++

            val pad = max(14, (minDim * 0.28f).toInt())
            val crop = Rect(
                (b.left - pad).coerceIn(0, bitmap.width - 1),
                (b.top - pad).coerceIn(0, bitmap.height - 1),
                (b.right + pad).coerceIn(1, bitmap.width),
                (b.bottom + pad).coerceIn(1, bitmap.height),
            )
            if (crop.width() < 12 || crop.height() < 12) return@map b

            val scale = min(2.0f, 1200f / max(crop.width(), crop.height()).coerceAtLeast(1)).coerceAtLeast(1.25f)
            val dstW = (crop.width() * scale).roundToInt().coerceAtLeast(32)
            val dstH = (crop.height() * scale).roundToInt().coerceAtLeast(32)
            val boosted = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
            val els = try {
                val contrast = 1.24f
                val translate = (-0.5f * contrast + 0.5f) * 255f
                val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(
                        ColorMatrix(
                            floatArrayOf(
                                contrast, 0f, 0f, 0f, translate,
                                0f, contrast, 0f, 0f, translate,
                                0f, 0f, contrast, 0f, translate,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        ),
                    )
                }
                Canvas(boosted).drawBitmap(bitmap, crop, Rect(0, 0, dstW, dstH), paint)
                runTile(client, boosted, 0, 0).map { el ->
                    ReaderOcrElement(
                        text = el.text,
                        left = (el.left / scale).roundToInt(),
                        top = (el.top / scale).roundToInt(),
                        right = (el.right / scale).roundToInt(),
                        bottom = (el.bottom / scale).roundToInt(),
                    )
                }
            } finally {
                boosted.recycle()
            }

            if (els.isEmpty()) return@map b
            val remerged = ReaderBubbleMerger.merge(
                rawElements = els,
                sourceLang = config.sourceLang,
                imageWidth = crop.width(),
                imageHeight = crop.height(),
                filterFurigana = config.filterFurigana,
                filterSfx = false,
            )
            val sep = if (config.sourceLang == TranslateSourceLang.KOREAN ||
                config.sourceLang == TranslateSourceLang.AUTO
            ) {
                " "
            } else {
                ""
            }
            val refined = ReaderBubbleMerger.cleanText(remerged.joinToString(sep) { it.text }, config.sourceLang)
            if (refined.length >= b.text.length) b.copy(text = refined) else b
        }
    }

    private suspend fun runTile(
        client: TextRecognizer,
        tile: Bitmap,
        offsetX: Int,
        offsetY: Int,
    ): List<ReaderOcrElement> {
        val result = client.process(InputImage.fromBitmap(tile, 0)).awaitTask()
        val elements = ArrayList<ReaderOcrElement>()
        for (block in result.textBlocks) {
            if (block.lines.isEmpty()) {
                val box = block.boundingBox ?: continue
                val txt = block.text.trim()
                if (txt.isNotEmpty()) {
                    elements.add(
                        ReaderOcrElement(
                            txt,
                            box.left + offsetX,
                            box.top + offsetY,
                            box.right + offsetX,
                            box.bottom + offsetY,
                        ),
                    )
                }
            } else {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    val txt = line.text.trim()
                    if (txt.isNotEmpty()) {
                        elements.add(
                            ReaderOcrElement(
                                txt,
                                box.left + offsetX,
                                box.top + offsetY,
                                box.right + offsetX,
                                box.bottom + offsetY,
                            ),
                        )
                    }
                }
            }
        }
        return elements
    }

    private fun deduplicate(first: List<ReaderOcrElement>, second: List<ReaderOcrElement>): List<ReaderOcrElement> {
        val out = ArrayList<ReaderOcrElement>(first.size + second.size)
        out.addAll(first)
        for (cand in second) {
            var dup = false
            for (i in out.indices) {
                val ex = out[i]
                val iw = max(0, min(ex.right, cand.right) - max(ex.left, cand.left))
                val ih = max(0, min(ex.bottom, cand.bottom) - max(ex.top, cand.top))
                if (iw > 0 && ih > 0) {
                    val minArea = min(
                        ex.width.toFloat() * ex.height,
                        cand.width.toFloat() * cand.height,
                    ).coerceAtLeast(1f)
                    if ((iw.toFloat() * ih) / minArea >= 0.45f) {
                        dup = true
                        if (cand.text.length > ex.text.length) out[i] = cand
                        break
                    }
                }
            }
            if (!dup) out.add(cand)
        }
        return out
    }

    suspend fun translateBatch(
        texts: List<String>,
        config: ReaderTranslateConfig,
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        if (config.sourceLang.code == config.targetLang.code) return@withContext texts

        val results = arrayOfNulls<String>(texts.size)
        val misses = LinkedHashMap<String, MutableList<Int>>()

        synchronized(textCache) {
            for (i in texts.indices) {
                val key = cacheKey(config, texts[i])
                val hit = textCache[key]
                if (hit != null) {
                    results[i] = hit
                } else {
                    misses.getOrPut(texts[i].trim()) { mutableListOf() }.add(i)
                }
            }
        }

        if (misses.isNotEmpty()) {
            val uniqueTexts = misses.values.map { texts[it.first()] }
            val recent = synchronized(chapterContext) { chapterContext.toList() }

            val translated = try {
                when (config.engine) {
                    TranslateEngine.FREE_ONLINE -> translateGoogleFree(uniqueTexts, config)
                    TranslateEngine.GEMINI -> translateGemini(uniqueTexts, config, recent)
                    TranslateEngine.OPENAI -> translateOpenAi(uniqueTexts, config, recent)
                    TranslateEngine.DEEPL -> translateDeepL(uniqueTexts, config)
                }
            } catch (_: Exception) {
                // Automatic fallback to free online if user API key fails
                if (config.engine != TranslateEngine.FREE_ONLINE) {
                    runCatching { translateGoogleFree(uniqueTexts, config) }.getOrDefault(uniqueTexts)
                } else {
                    uniqueTexts
                }
            }

            synchronized(textCache) {
                var k = 0
                for (indices in misses.values) {
                    val orig = texts[indices.first()]
                    val tx = translated.getOrElse(k) { orig }
                    for (idx in indices) results[idx] = tx
                    textCache[cacheKey(config, orig)] = tx
                    k++
                }
            }
        }

        val finalList = results.mapIndexed { idx, v -> v ?: texts[idx] }
        synchronized(chapterContext) {
            for (line in finalList) {
                if (line.length >= 2) {
                    if (chapterContext.size >= 8) chapterContext.removeFirst()
                    chapterContext.addLast(line.take(80))
                }
            }
        }
        finalList
    }

    fun clearContextAndCache() {
        synchronized(textCache) { textCache.clear() }
        synchronized(chapterContext) { chapterContext.clear() }
    }

    private suspend fun translateGoogleFree(texts: List<String>, config: ReaderTranslateConfig): List<String> {
        val sl = config.sourceLang.code
        val tl = config.targetLang.code
        if (texts.size == 1) return listOf(translateGoogleSingle(texts[0], sl, tl))

        val joined = texts.joinToString(BATCH_DELIM)
        val raw = translateGoogleSingle(joined, sl, tl)
        val parts = raw.split(SPLIT_REGEX).map { it.trim() }
        if (parts.size == texts.size && parts.none { it.isEmpty() }) return parts

        return coroutineScope {
            texts.map { item -> async(Dispatchers.IO) { translateGoogleSingle(item, sl, tl) } }.awaitAll()
        }
    }

    private fun translateGoogleSingle(text: String, sl: String, tl: String): String {
        val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t")
        val body = "q=" + URLEncoder.encode(text, "UTF-8")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5000
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            setRequestProperty("User-Agent", "Mozilla/5.0")
            setRequestProperty("Connection", "keep-alive")
        }
        val response = try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val sentences = JSONArray(response).getJSONArray(0)
        val sb = StringBuilder(text.length * 2)
        for (i in 0 until sentences.length()) {
            val piece = sentences.optJSONArray(i)?.optString(0, "").orEmpty()
            if (piece.isNotEmpty() && piece != "null") sb.append(piece)
        }
        return sb.toString().trim().ifEmpty { text }
    }

    private fun translateGemini(
        texts: List<String>,
        config: ReaderTranslateConfig,
        recent: List<String>,
    ): List<String> {
        val key = config.apiKey.trim()
        require(key.isNotEmpty())
        val model = config.apiModel.trim().ifEmpty { "gemini-2.5-flash" }
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
        val prompt = buildMangaPrompt(texts, config, recent)

        val genCfg = JSONObject().apply {
            put("temperature", 0.15)
            put("responseMimeType", "application/json")
            if (model.contains("2.5")) put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))),
            )
            put("generationConfig", genCfg)
        }
        val body = postJson(endpoint, payload.toString(), emptyMap())
        val txt = JSONObject(body)
            .getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
            .getString("text")
        return parseJsonArray(txt, texts)
    }

    private fun translateOpenAi(
        texts: List<String>,
        config: ReaderTranslateConfig,
        recent: List<String>,
    ): List<String> {
        val key = config.apiKey.trim()
        require(key.isNotEmpty())
        val base = config.apiBaseUrl.trim().ifEmpty { "https://api.openai.com/v1" }.trimEnd('/')
        val model = config.apiModel.trim().ifEmpty { "gpt-4o-mini" }
        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.15)
            put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject().put(
                            "role",
                            "system",
                        ).put(
                            "content",
                            "Expert manga translator. Output ONLY a JSON string array of exact same length.",
                        ),
                    )
                    .put(JSONObject().put("role", "user").put("content", buildMangaPrompt(texts, config, recent))),
            )
        }
        val body = postJson("$base/chat/completions", payload.toString(), mapOf("Authorization" to "Bearer $key"))
        val txt = JSONObject(
            body,
        ).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        return parseJsonArray(txt, texts)
    }

    private fun translateDeepL(texts: List<String>, config: ReaderTranslateConfig): List<String> {
        val key = config.apiKey.trim()
        require(key.isNotEmpty())
        val endpoint = config.apiBaseUrl.trim().ifEmpty {
            if (key.endsWith(":fx")) "https://api-free.deepl.com/v2/translate" else "https://api.deepl.com/v2/translate"
        }
        val payload = JSONObject().apply {
            put("text", JSONArray(texts))
            put("target_lang", config.targetLang.code.uppercase())
            if (config.sourceLang != TranslateSourceLang.AUTO) {
                put("source_lang", config.sourceLang.code.uppercase())
            }
        }
        val body = postJson(endpoint, payload.toString(), mapOf("Authorization" to "DeepL-Auth-Key $key"))
        val arr = JSONObject(body).getJSONArray("translations")
        return List(texts.size) { i ->
            if (i < arr.length()) arr.getJSONObject(i).optString("text", texts[i]) else texts[i]
        }
    }

    private fun buildMangaPrompt(
        texts: List<String>,
        config: ReaderTranslateConfig,
        recent: List<String>,
    ): String = buildString(256) {
        append("Translate manga bubbles from ").append(config.sourceLang.label)
            .append(" to concise, natural ").append(config.targetLang.label)
            .append(". Return ONLY a JSON array of ").append(texts.size).append(" strings.\n")
        val glossary = config.glossary.trim()
        if (glossary.isNotEmpty()) append("Glossary: ").append(glossary.take(300)).append('\n')
        if (recent.isNotEmpty()) append("Prev lines: ").append(recent.joinToString(" | ").take(360)).append('\n')
        append("Input: ").append(JSONArray(texts).toString())
    }

    private fun parseJsonArray(raw: String, fallback: List<String>): List<String> {
        val s = raw.indexOf('[')
        val e = raw.lastIndexOf(']')
        if (s == -1 || e <= s) return fallback
        val arr = JSONArray(raw.substring(s, e + 1))
        return List(fallback.size) { i ->
            if (i < arr.length()) arr.optString(i, fallback[i]).ifBlank { fallback[i] } else fallback[i]
        }
    }

    private fun postJson(urlString: String, jsonBody: String, headers: Map<String, String>): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 6000
            readTimeout = 10000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Connection", "keep-alive")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            body
        } finally {
            conn.disconnect()
        }
    }

    private fun cacheKey(config: ReaderTranslateConfig, text: String): String =
        "${config.engine.id}|${config.sourceLang.code}->${config.targetLang.code}|${text.trim()}"

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { err ->
            if (cont.isActive) cont.resumeWithException(err)
        }
    }

    companion object {
        private const val BATCH_DELIM = "\n@@99@@\n"
        private val SPLIT_REGEX = Regex("\\s*@@\\s*99\\s*@@\\s*")
    }
}
