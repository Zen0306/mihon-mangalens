package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Base64
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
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
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.ArrayDeque
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device Play Services ML Kit OCR (with screentone-cleaned small-text enhancement) +
 * multi-engine batch translator:
 * - Free Online (multi-endpoint resilient + glossary name locking)
 * - Offline ML Kit on-device fallback
 * - User-provided API keys for Gemini Flash (text + optional Vision AI), OpenAI-Compatible (text + Vision), and DeepL
 * - Per-manga scoped dialogue memory and per-manga glossary enforcement
 */
class ReaderOcrAndTranslator {

    private var activeOcrLang: TranslateSourceLang? = null
    private var recognizer: TextRecognizer? = null

    private var activeOfflinePair: Pair<String, String>? = null
    private var offlineTranslator: Translator? = null

    private val textCache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 2000
    }

    private val mangaContexts = object : LinkedHashMap<Long, ArrayDeque<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ArrayDeque<String>>?): Boolean =
            size > 16
    }

    private val detectedMangaLangs = java.util.concurrent.ConcurrentHashMap<Long, TranslateSourceLang>()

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

    @Synchronized
    private fun getOfflineTranslator(srcCode: String, dstCode: String): Translator? {
        val mlSrc = toMlKitLang(srcCode) ?: return null
        val mlDst = toMlKitLang(dstCode) ?: return null
        if (mlSrc == mlDst) return null
        val pair = mlSrc to mlDst
        if (activeOfflinePair == pair && offlineTranslator != null) return offlineTranslator
        offlineTranslator?.close()
        val opts = TranslatorOptions.Builder()
            .setSourceLanguage(mlSrc)
            .setTargetLanguage(mlDst)
            .build()
        val client = Translation.getClient(opts)
        activeOfflinePair = pair
        offlineTranslator = client
        return client
    }

    suspend fun recognizeBubbles(
        bitmap: Bitmap,
        config: ReaderTranslateConfig,
    ): List<ReaderMergedBubble> {
        var effectiveLang = config.sourceLang
        var raw: List<ReaderOcrElement>

        if (config.sourceLang == TranslateSourceLang.AUTO) {
            val cached = if (config.mangaId > 0L) detectedMangaLangs[config.mangaId] else null
            if (cached != null) {
                effectiveLang = cached
                raw = recognizeTiled(getRecognizer(effectiveLang), bitmap)
            } else {
                // Probe with Japanese recognizer first (reads Japanese, Chinese Kanji, and Latin);
                // if output lacks Kana/Kanji and is sparse, probe Korean Hangul too.
                val jpProbe = recognizeTiled(getRecognizer(TranslateSourceLang.JAPANESE), bitmap)
                val detected = ReaderTranslationPolisher.detectScriptLanguage(jpProbe.map { it.text })
                if (detected == TranslateSourceLang.JAPANESE || detected == TranslateSourceLang.CHINESE) {
                    effectiveLang = detected
                    raw = jpProbe
                } else {
                    val krProbe = recognizeTiled(getRecognizer(TranslateSourceLang.KOREAN), bitmap)
                    val krDetected = ReaderTranslationPolisher.detectScriptLanguage(krProbe.map { it.text })
                    if (krDetected == TranslateSourceLang.KOREAN) {
                        effectiveLang = TranslateSourceLang.KOREAN
                        raw = krProbe
                    } else {
                        effectiveLang = detected ?: TranslateSourceLang.AUTO
                        raw = if (jpProbe.size >= krProbe.size) jpProbe else krProbe
                    }
                }
                if (config.mangaId > 0L && effectiveLang != TranslateSourceLang.AUTO) {
                    detectedMangaLangs[config.mangaId] = effectiveLang
                }
            }
        } else {
            raw = recognizeTiled(getRecognizer(effectiveLang), bitmap)
        }

        val effectiveConfig = if (effectiveLang != config.sourceLang) {
            config.copy(sourceLang = effectiveLang)
        } else {
            config
        }

        var merged = ReaderBubbleMerger.merge(
            rawElements = raw,
            sourceLang = effectiveConfig.sourceLang,
            imageWidth = bitmap.width,
            imageHeight = bitmap.height,
            filterFurigana = effectiveConfig.filterFurigana,
            filterSfx = effectiveConfig.filterSfx,
        )
        if (effectiveConfig.smallTextBoost && merged.isNotEmpty()) {
            merged = refineSmallBubbles(getRecognizer(effectiveConfig.sourceLang), bitmap, merged, effectiveConfig)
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

    /**
     * Stage-2 high-res re-OCR for small, low-contrast, or screentone-backed bubbles.
     * Applies percentile auto-leveling and mild halftone smoothing before 2.35x upscaling.
     */
    private suspend fun refineSmallBubbles(
        client: TextRecognizer,
        bitmap: Bitmap,
        bubbles: List<ReaderMergedBubble>,
        config: ReaderTranslateConfig,
    ): List<ReaderMergedBubble> {
        var count = 0
        return bubbles.map { b ->
            val minDim = min(b.width, b.height)
            val isDarkBg = sampleBubbleBgLuma(bitmap, b) < 108
            val needsBoost = minDim < 104 || b.width < 76 || b.height < 76 || isDarkBg
            if (!needsBoost || count >= 12) return@map b
            count++

            val pad = max(14, (minDim * 0.28f).toInt())
            val crop = Rect(
                (b.left - pad).coerceIn(0, bitmap.width - 1),
                (b.top - pad).coerceIn(0, bitmap.height - 1),
                (b.right + pad).coerceIn(1, bitmap.width),
                (b.bottom + pad).coerceIn(1, bitmap.height),
            )
            if (crop.width() < 12 || crop.height() < 12) return@map b

            val scale = min(2.35f, 1400f / max(crop.width(), crop.height()).coerceAtLeast(1)).coerceAtLeast(1.25f)
            val dstW = (crop.width() * scale).roundToInt().coerceAtLeast(32)
            val dstH = (crop.height() * scale).roundToInt().coerceAtLeast(32)
            val boosted = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
            val els = try {
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                Canvas(boosted).drawBitmap(bitmap, crop, Rect(0, 0, dstW, dstH), paint)
                enhanceCropForOcr(boosted)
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

    private fun sampleBubbleBgLuma(bitmap: Bitmap, b: ReaderMergedBubble): Int {
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        val stepX = max(1, b.width / 4)
        val stepY = max(1, b.height / 4)
        var sum = 0
        var cnt = 0
        fun sample(x: Int, y: Int) {
            val c = bitmap.getPixel(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
            sum += (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8
            cnt++
        }
        for (i in 0..4) {
            sample(b.left + i * stepX, b.top - 2)
            sample(b.left + i * stepX, b.bottom + 2)
            sample(b.left - 2, b.top + i * stepY)
            sample(b.right + 2, b.top + i * stepY)
        }
        return if (cnt > 0) sum / cnt else 255
    }

    /**
     * Stretches local luminance (5th..95th percentile) and suppresses fine halftone screentone
     * noise so small kanji strokes stand out clearly for ML Kit OCR.
     */
    private fun enhanceCropForOcr(bitmap: Bitmap) {
        val w = bitmap.width
        val h = bitmap.height
        val total = w * h
        if (total < 64 || total > 2_000_000) return

        val pixels = IntArray(total)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val hist = IntArray(256)
        val lumas = IntArray(total)
        var highFreqTransitions = 0
        for (i in 0 until total) {
            val c = pixels[i]
            val y = (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8
            lumas[i] = y
            hist[y]++
            if (i > 0 && abs(y - lumas[i - 1]) in 26..130) {
                highFreqTransitions++
            }
        }

        val lowTarget = (total * 0.04f).toInt()
        val medianTarget = total / 2
        val highTarget = (total * 0.94f).toInt()
        var acc = 0
        var pLow = 0
        var pMedian = 128
        var pHigh = 255
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= lowTarget) {
                pLow = v
                break
            }
        }
        acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= medianTarget) {
                pMedian = v
                break
            }
        }
        acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= highTarget) {
                pHigh = v
                break
            }
        }

        val span = (pHigh - pLow).coerceAtLeast(36)
        val isDarkBubble = pMedian < 108
        val isNoisyScreentone = highFreqTransitions > total * 0.16f

        if (isNoisyScreentone && w >= 5 && h >= 5) {
            // Mild 3x3 cross-weighted blur flattens halftone dots while preserving kanji edges
            val smoothed = IntArray(total)
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    val v = (
                        lumas[idx] * 4 +
                            lumas[idx - 1] + lumas[idx + 1] +
                            lumas[idx - w] + lumas[idx + w]
                        ) shr 3
                    smoothed[idx] = v
                }
            }
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    lumas[row + x] = smoothed[row + x]
                }
            }
        }

        val invSpan = 255f / span
        for (i in 0 until total) {
            val stretched = (((lumas[i] - pLow) * invSpan).roundToInt()).coerceIn(0, 255)
            // Soft S-curve around mid-gray to crisp up anti-aliased kanji edges
            val boosted = when {
                stretched > 218 -> 255
                stretched < 38 -> 0
                else -> ((stretched - 128) * 1.18f + 128f).roundToInt().coerceIn(0, 255)
            }
            // ML Kit OCR is dramatically more accurate on dark ink over light background
            val finalLuma = if (isDarkBubble) 255 - boosted else boosted
            pixels[i] = Color.rgb(finalLuma, finalLuma, finalLuma)
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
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
                    val minArea =
                        min(ex.width.toFloat() * ex.height, cand.width.toFloat() * cand.height).coerceAtLeast(1f)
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

    /**
     * Translates a page's bubbles, using Vision AI when enabled with the user's own API key,
     * otherwise running fast batched text translation with glossary locking and fallbacks.
     */
    suspend fun translateBubbles(
        bitmap: Bitmap,
        bubbles: List<ReaderMergedBubble>,
        config: ReaderTranslateConfig,
    ): List<String> = withContext(Dispatchers.IO) {
        if (bubbles.isEmpty()) return@withContext emptyList()
        val texts = bubbles.map { it.text }
        if (config.sourceLang.code == config.targetLang.code) return@withContext texts

        val glossaryEntries = ReaderGlossaryProcessor.parseEntries(config.glossary, config.mangaGlossary)

        if (config.effectiveVisionMode) {
            val recent = getRecentContext(config.mangaId)
            val visionResult = runCatching {
                val annotatedBase64 = encodeAnnotatedPageJpeg(bitmap, bubbles)
                when (config.engine) {
                    TranslateEngine.GEMINI ->
                        translateGeminiVision(annotatedBase64, texts, config, glossaryEntries, recent)
                    TranslateEngine.OPENAI ->
                        translateOpenAiVision(annotatedBase64, texts, config, glossaryEntries, recent)
                    else -> null
                }
            }.getOrNull()

            if (visionResult != null && visionResult.size == texts.size) {
                val polished = ReaderGlossaryProcessor.restoreTerms(
                    visionResult,
                    ReaderGlossaryProcessor.LockedBatch(visionResult, emptyMap()),
                    glossaryEntries,
                ).map { ReaderTranslationPolisher.polish(it, config.targetLang) }
                recordContext(config.mangaId, polished)
                return@withContext polished
            }
        }

        translateBatch(texts, config)
    }

    suspend fun translateBatch(
        texts: List<String>,
        config: ReaderTranslateConfig,
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val effectiveSource = if (config.sourceLang == TranslateSourceLang.AUTO && config.mangaId > 0L) {
            detectedMangaLangs[config.mangaId] ?: config.sourceLang
        } else {
            config.sourceLang
        }
        val resolvedConfig = if (effectiveSource != config.sourceLang) {
            config.copy(sourceLang = effectiveSource)
        } else {
            config
        }
        if (resolvedConfig.sourceLang.code == resolvedConfig.targetLang.code) return@withContext texts

        val useHonorificDefaults =
            resolvedConfig.honorificMode == TranslateHonorificMode.KEEP &&
                resolvedConfig.sourceLang == TranslateSourceLang.JAPANESE &&
                resolvedConfig.targetLang == TranslateTargetLang.ENGLISH
        val glossaryEntries = ReaderGlossaryProcessor.parseEntries(
            resolvedConfig.glossary,
            resolvedConfig.mangaGlossary,
            includeHonorificDefaults = useHonorificDefaults,
        )
        val glossarySig = glossaryEntries.hashCode()

        val results = arrayOfNulls<String>(texts.size)
        val misses = LinkedHashMap<String, MutableList<Int>>()

        synchronized(textCache) {
            for (i in texts.indices) {
                val key = cacheKey(resolvedConfig, glossarySig, texts[i])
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
            val recent = getRecentContext(resolvedConfig.mangaId)

            val translated = translateWithFallbackChain(uniqueTexts, resolvedConfig, glossaryEntries, recent)
                .map { ReaderTranslationPolisher.polish(it, resolvedConfig.targetLang) }

            synchronized(textCache) {
                var k = 0
                for (indices in misses.values) {
                    val orig = texts[indices.first()]
                    val tx = translated.getOrElse(k) { orig }
                    for (idx in indices) results[idx] = tx
                    textCache[cacheKey(resolvedConfig, glossarySig, orig)] = tx
                    k++
                }
            }
        }

        val finalList = results.mapIndexed { idx, v -> v ?: texts[idx] }
        recordContext(resolvedConfig.mangaId, finalList)
        finalList
    }

    private suspend fun translateWithFallbackChain(
        uniqueTexts: List<String>,
        config: ReaderTranslateConfig,
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
        recent: List<String>,
    ): List<String> {
        val primary = runCatching {
            when (config.engine) {
                TranslateEngine.FREE_ONLINE -> translateFreeOnlineWithGlossary(uniqueTexts, config, glossaryEntries)
                TranslateEngine.OFFLINE_MLKIT -> translateOfflineMlKitWithGlossary(uniqueTexts, config, glossaryEntries)
                TranslateEngine.GEMINI -> {
                    val raw = translateGemini(uniqueTexts, config, glossaryEntries, recent)
                    ReaderGlossaryProcessor.restoreTerms(
                        raw,
                        ReaderGlossaryProcessor.LockedBatch(raw, emptyMap()),
                        glossaryEntries,
                    )
                }
                TranslateEngine.OPENAI -> {
                    val raw = translateOpenAi(uniqueTexts, config, glossaryEntries, recent)
                    ReaderGlossaryProcessor.restoreTerms(
                        raw,
                        ReaderGlossaryProcessor.LockedBatch(raw, emptyMap()),
                        glossaryEntries,
                    )
                }
                TranslateEngine.DEEPL -> {
                    val locked = ReaderGlossaryProcessor.lockTerms(uniqueTexts, glossaryEntries)
                    val raw = translateDeepL(locked.texts, config)
                    ReaderGlossaryProcessor.restoreTerms(raw, locked, glossaryEntries)
                }
            }
        }.getOrNull()

        if (primary != null && primary.size == uniqueTexts.size) return primary

        // Fallback 1: Free Online (if user API key failed, quota ran out, or offline model missing)
        if (config.engine != TranslateEngine.FREE_ONLINE) {
            val freeFallback = runCatching {
                translateFreeOnlineWithGlossary(uniqueTexts, config, glossaryEntries)
            }.getOrNull()
            if (freeFallback != null && freeFallback.size == uniqueTexts.size) return freeFallback
        }

        // Fallback 2: On-device Offline ML Kit (if user has no internet connection)
        if (config.engine != TranslateEngine.OFFLINE_MLKIT) {
            val offlineFallback = runCatching {
                translateOfflineMlKitWithGlossary(uniqueTexts, config, glossaryEntries)
            }.getOrNull()
            if (offlineFallback != null && offlineFallback.size == uniqueTexts.size) return offlineFallback
        }

        return uniqueTexts
    }

    fun invalidateTexts(texts: List<String>) {
        if (texts.isEmpty()) return
        val targets = texts.map { it.trim() }.toSet()
        synchronized(textCache) {
            val it = textCache.keys.iterator()
            while (it.hasNext()) {
                val key = it.next()
                if (targets.any { t -> key.endsWith("|$t") }) it.remove()
            }
        }
    }

    fun clearContextAndCache() {
        synchronized(textCache) { textCache.clear() }
        synchronized(mangaContexts) { mangaContexts.clear() }
        detectedMangaLangs.clear()
    }

    private fun getRecentContext(mangaId: Long): List<String> = synchronized(mangaContexts) {
        mangaContexts[mangaId]?.toList().orEmpty()
    }

    private fun recordContext(mangaId: Long, lines: List<String>) {
        synchronized(mangaContexts) {
            val deque = mangaContexts.getOrPut(mangaId) { ArrayDeque(12) }
            for (line in lines) {
                if (line.length >= 2) {
                    if (deque.size >= 12) deque.removeFirst()
                    deque.addLast(line.take(90))
                }
            }
        }
    }

    private suspend fun translateFreeOnlineWithGlossary(
        texts: List<String>,
        config: ReaderTranslateConfig,
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
    ): List<String> {
        val locked = ReaderGlossaryProcessor.lockTerms(texts, glossaryEntries)
        val raw = translateGoogleFree(locked.texts, config)
        return ReaderGlossaryProcessor.restoreTerms(raw, locked, glossaryEntries)
    }

    private suspend fun translateOfflineMlKitWithGlossary(
        texts: List<String>,
        config: ReaderTranslateConfig,
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
    ): List<String> {
        val src = if (config.sourceLang == TranslateSourceLang.AUTO) "ja" else config.sourceLang.code
        val translator = getOfflineTranslator(src, config.targetLang.code)
            ?: throw IllegalStateException("Unsupported offline pair $src->${config.targetLang.code}")
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).awaitTask()

        val locked = ReaderGlossaryProcessor.lockTerms(texts, glossaryEntries)
        val translated = locked.texts.map { item ->
            runCatching { translator.translate(item).awaitTask().trim() }.getOrDefault(item)
        }
        return ReaderGlossaryProcessor.restoreTerms(translated, locked, glossaryEntries)
    }

    data class ApiKeyTestResult(
        val ok: Boolean,
        val message: String,
        val latencyMs: Long,
    )

    /**
     * Verifies the user's own Gemini, OpenAI-Compatible, or DeepL API key & settings with a
     * lightweight single-word probe so invalid keys/models are spotted immediately.
     */
    suspend fun testApiKey(config: ReaderTranslateConfig): ApiKeyTestResult = withContext(Dispatchers.IO) {
        if (!config.engine.requiresUserApiKey) {
            return@withContext ApiKeyTestResult(true, "${config.engine.label} needs no API key", 0L)
        }
        if (config.apiKey.isBlank()) {
            return@withContext ApiKeyTestResult(false, "Enter your ${config.engine.label} API key first", 0L)
        }
        val started = System.currentTimeMillis()
        val sample = listOf("こんにちは")
        val result = runCatching {
            when (config.engine) {
                TranslateEngine.GEMINI -> translateGemini(sample, config, emptyList(), emptyList())
                TranslateEngine.OPENAI -> translateOpenAi(sample, config, emptyList(), emptyList())
                TranslateEngine.DEEPL -> translateDeepL(sample, config)
                else -> sample
            }
        }
        val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
        result.fold(
            onSuccess = { out ->
                val preview = out.firstOrNull().orEmpty().take(28)
                ApiKeyTestResult(true, "✓ ${config.engine.label} OK ($elapsed ms · \"$preview\")", elapsed)
            },
            onFailure = { err ->
                val detail = err.message?.take(64) ?: err.javaClass.simpleName
                ApiKeyTestResult(false, "✗ Failed ($detail)", elapsed)
            },
        )
    }

    private suspend fun translateGoogleFree(texts: List<String>, config: ReaderTranslateConfig): List<String> {
        val sl = config.sourceLang.code
        val tl = config.targetLang.code
        if (texts.size == 1) return listOf(translateFreeSingleResilient(texts[0], sl, tl))
        if (texts.size > 10) {
            return texts.chunked(10).flatMap { chunk -> translateGoogleFree(chunk, config) }
        }

        val joined = texts.joinToString(BATCH_DELIM)
        val raw = translateFreeSingleResilient(joined, sl, tl)
        val parts = raw.split(SPLIT_REGEX).map { it.trim() }
        if (parts.size == texts.size && parts.none { it.isEmpty() }) return parts

        return coroutineScope {
            texts.map { item -> async(Dispatchers.IO) { translateFreeSingleResilient(item, sl, tl) } }.awaitAll()
        }
    }

    private fun translateFreeSingleResilient(text: String, sl: String, tl: String): String {
        val primary = runCatching { translateGoogleGtx(text, sl, tl) }.getOrNull()
        if (!primary.isNullOrBlank()) return primary
        val secondary = runCatching { translateGoogleDictEndpoint(text, sl, tl) }.getOrNull()
        if (!secondary.isNullOrBlank()) return secondary
        return translateLingvaFallback(text, sl, tl)
    }

    /**
     * Independent 3rd free open-source fallback used if both Google free endpoints throttle.
     */
    private fun translateLingvaFallback(text: String, sl: String, tl: String): String {
        val encoded = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
        val url = URL("https://lingva.ml/api/v1/$sl/$tl/$encoded")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        val response = try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        return JSONObject(response).optString("translation", text).trim().ifEmpty { text }
    }

    private fun translateGoogleGtx(text: String, sl: String, tl: String): String {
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

    /**
     * Secondary free endpoint used automatically if translate.googleapis.com temporarily rate-limits.
     */
    private fun translateGoogleDictEndpoint(text: String, sl: String, tl: String): String {
        val url = URL("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$sl&tl=$tl")
        val body = "q=" + URLEncoder.encode(text, "UTF-8")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5000
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        val response = try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val arr = JSONArray(response)
        val first = arr.opt(0)
        return when (first) {
            is String -> first.trim().ifEmpty { text }
            is JSONArray -> first.optString(0, text).trim().ifEmpty { text }
            else -> text
        }
    }

    /**
     * Draws numbered corner markers [1..N] on a lightweight copy of the page so a user's
     * Vision LLM can read small/stylized kanji and expressions directly from the artwork.
     */
    private fun encodeAnnotatedPageJpeg(bitmap: Bitmap, bubbles: List<ReaderMergedBubble>): String {
        val maxSide = 1280f
        val scale = min(1f, maxSide / max(bitmap.width, bitmap.height).coerceAtLeast(1))
        val outW = (bitmap.width * scale).roundToInt().coerceAtLeast(64)
        val outH = (bitmap.height * scale).roundToInt().coerceAtLeast(64)

        val preview = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(preview)
            canvas.drawBitmap(bitmap, null, Rect(0, 0, outW, outH), Paint(Paint.FILTER_BITMAP_FLAG))

            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
                color = Color.rgb(220, 38, 38)
            }
            val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.rgb(220, 38, 38)
            }
            val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                typeface = Typeface.DEFAULT_BOLD
                textSize = 18f
            }

            bubbles.forEachIndexed { idx, b ->
                val l = b.left * scale
                val t = b.top * scale
                val r = b.right * scale
                val bot = b.bottom * scale
                canvas.drawRect(l, t, r, bot, boxPaint)

                val tag = "${idx + 1}"
                val tw = badgeText.measureText(tag)
                val bx = l.coerceIn(0f, (outW - tw - 10f).coerceAtLeast(0f))
                val by = (t - 22f).coerceAtLeast(0f)
                canvas.drawRoundRect(RectF(bx, by, bx + tw + 10f, by + 22f), 4f, 4f, badgeBg)
                canvas.drawText(tag, bx + 5f, by + 16f, badgeText)
            }

            val baos = ByteArrayOutputStream(96 * 1024)
            preview.compress(Bitmap.CompressFormat.JPEG, 76, baos)
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (!preview.isRecycled) preview.recycle()
        }
    }

    private fun translateGeminiVision(
        imageBase64: String,
        ocrDrafts: List<String>,
        config: ReaderTranslateConfig,
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
        recent: List<String>,
    ): List<String> {
        val key = config.apiKey.trim()
        require(key.isNotEmpty())
        val model = config.apiModel.trim().ifEmpty { "gemini-2.5-flash" }
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
        val prompt = buildVisionMangaPrompt(ocrDrafts, config, glossaryEntries, recent)

        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", imageBase64),
                ),
            )

        val genCfg = JSONObject().apply {
            put("temperature", 0.15)
            put("responseMimeType", "application/json")
            if (model.contains("2.5")) put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put("generationConfig", genCfg)
        }
        val body = postJson(endpoint, payload.toString(), emptyMap(), readTimeoutMs = 18000)
        val txt = JSONObject(body)
            .getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
            .getString("text")
        return parseJsonArray(txt, ocrDrafts)
    }

    private fun translateOpenAiVision(
        imageBase64: String,
        ocrDrafts: List<String>,
        config: ReaderTranslateConfig,
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
        recent: List<String>,
    ): List<String> {
        val key = config.apiKey.trim()
        require(key.isNotEmpty())
        val base = config.apiBaseUrl.trim().ifEmpty { "https://api.openai.com/v1" }.trimEnd('/')
        val model = config.apiModel.trim().ifEmpty { "gpt-4o-mini" }
        val userContent = JSONArray()
            .put(
                JSONObject()
                    .put("type", "text")
                    .put("text", buildVisionMangaPrompt(ocrDrafts, config, glossaryEntries, recent)),
            )
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$imageBase64")),
            )

        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.15)
            put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("role", "system")
                            .put(
                                "content",
                                "Expert manga scanlation translator. Read numbered bubbles directly from the page, " +
                                    "fix OCR mistakes, and output ONLY a JSON string array of exact length.",
                            ),
                    )
                    .put(JSONObject().put("role", "user").put("content", userContent)),
            )
        }
        val body = postJson(
            "$base/chat/completions",
            payload.toString(),
            mapOf("Authorization" to "Bearer $key"),
            readTimeoutMs = 18000,
        )
        val txt = JSONObject(body)
            .getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content")
        return parseJsonArray(txt, ocrDrafts)
    }

    private fun translateGemini(
        texts: List<String>,
        config: ReaderTranslateConfig,
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
        recent: List<String>,
    ): List<String> {
        val key = config.apiKey.trim()
        require(key.isNotEmpty())
        val model = config.apiModel.trim().ifEmpty { "gemini-2.5-flash" }
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
        val prompt = buildMangaPrompt(texts, config, glossaryEntries, recent)

        val genCfg = JSONObject().apply {
            put("temperature", 0.15)
            put("responseMimeType", "application/json")
            if (model.contains("2.5")) put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))),
                ),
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
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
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
                        JSONObject()
                            .put("role", "system")
                            .put(
                                "content",
                                "Expert manga translator. Output ONLY a JSON string array of exact same length.",
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", buildMangaPrompt(texts, config, glossaryEntries, recent)),
                    ),
            )
        }
        val body = postJson("$base/chat/completions", payload.toString(), mapOf("Authorization" to "Bearer $key"))
        val txt = JSONObject(body)
            .getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content")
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
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
        recent: List<String>,
    ): String = buildString(320) {
        append("Translate these manga speech bubbles from ").append(config.sourceLang.label)
            .append(" to concise, natural ").append(config.targetLang.label)
            .append(" comic dialogue. Return ONLY a JSON array of ").append(texts.size).append(" strings.\n")
        append("Style: ").append(config.honorificMode.promptRule).append('\n')
        val glossaryStr = ReaderGlossaryProcessor.formatForPrompt(glossaryEntries)
        if (glossaryStr.isNotEmpty()) append("Glossary (strict): ").append(glossaryStr.take(450)).append('\n')
        if (recent.isNotEmpty()) {
            append("Previous lines in this series: ").append(recent.joinToString(" | ").take(420)).append('\n')
        }
        append("Input: ").append(JSONArray(texts).toString())
    }

    private fun buildVisionMangaPrompt(
        ocrDrafts: List<String>,
        config: ReaderTranslateConfig,
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
        recent: List<String>,
    ): String = buildString(420) {
        append("This manga page has ").append(ocrDrafts.size)
            .append(" red numbered boxes [1..").append(ocrDrafts.size).append("].\n")
        append("Read the ACTUAL ").append(config.sourceLang.label)
            .append(" text inside each numbered box directly from the image (correcting any OCR errors below), ")
            .append("use visual clues (speaker gender, emotion, shouting vs. whisper, narration) and translate into ")
            .append("concise, natural ").append(config.targetLang.label).append(" manga lettering.\n")
        append("Style: ").append(config.honorificMode.promptRule).append('\n')
        val glossaryStr = ReaderGlossaryProcessor.formatForPrompt(glossaryEntries)
        if (glossaryStr.isNotEmpty()) append("Glossary (strict): ").append(glossaryStr.take(450)).append('\n')
        if (recent.isNotEmpty()) {
            append("Previous lines in this series: ").append(recent.joinToString(" | ").take(420)).append('\n')
        }
        append("OCR drafts (may have misread kanji): ").append(JSONArray(ocrDrafts).toString()).append('\n')
        append("Return ONLY a JSON array of exactly ").append(ocrDrafts.size).append(" translated strings in order 1..")
            .append(ocrDrafts.size).append(".")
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

    private fun postJson(
        urlString: String,
        jsonBody: String,
        headers: Map<String, String>,
        readTimeoutMs: Int = 10000,
    ): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 6000
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Connection", "keep-alive")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body =
                stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } }
                    .orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            body
        } finally {
            conn.disconnect()
        }
    }

    private fun cacheKey(config: ReaderTranslateConfig, glossarySig: Int, text: String): String =
        "${config.engine.id}|${config.honorificMode.id}|${config.sourceLang.code}->${config.targetLang.code}|$glossarySig|${text.trim()}"

    private fun toMlKitLang(code: String): String? = when (code) {
        "ja" -> TranslateLanguage.JAPANESE
        "ko" -> TranslateLanguage.KOREAN
        "zh" -> TranslateLanguage.CHINESE
        "en" -> TranslateLanguage.ENGLISH
        "es" -> TranslateLanguage.SPANISH
        "fr" -> TranslateLanguage.FRENCH
        "de" -> TranslateLanguage.GERMAN
        "pt" -> TranslateLanguage.PORTUGUESE
        "id" -> TranslateLanguage.INDONESIAN
        "vi" -> TranslateLanguage.VIETNAMESE
        "th" -> TranslateLanguage.THAI
        "ar" -> TranslateLanguage.ARABIC
        "ru" -> TranslateLanguage.RUSSIAN
        else -> null
    }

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
