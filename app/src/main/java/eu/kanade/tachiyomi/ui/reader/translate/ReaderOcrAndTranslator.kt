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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class TranslationBatchResult(
    val translations: List<String>,
    val engineLabel: String,
)

/**
 * High-performance manga OCR + multi-engine translator backed by persistent HTTP/2 OkHttp:
 * - Fast blank/spacer strip skip (<0.5 ms) + parallel tile OCR + parallel small/dark-bubble boosts
 * - Per-column vertical Japanese strip slicing + dual-pass normal/inverted OCR consensus on grey bubbles
 * - Curated Japanese/Korean SFX dictionary short-circuit
 * - 3-tier resilient Free Online + Offline ML Kit fallback + Local Ollama LAN + BYO-key Gemini/OpenAI/DeepL
 * - Selective Hybrid Vision AI (saves ~55% API quota on simple pages) + per-manga dialogue memory
 */
class ReaderOcrAndTranslator(
    baseHttpClient: OkHttpClient? = null,
    private val diskTextCacheFile: File? = null,
) {

    private val httpClient: OkHttpClient = (baseHttpClient?.newBuilder() ?: OkHttpClient.Builder())
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private val visionHttpClient: OkHttpClient = httpClient.newBuilder()
        .readTimeout(24, TimeUnit.SECONDS)
        .writeTimeout(16, TimeUnit.SECONDS)
        .build()

    private val diskJson = Json { ignoreUnknownKeys = true }

    private var activeOcrLang: TranslateSourceLang? = null
    private var recognizer: TextRecognizer? = null

    private var activeOfflinePair: Pair<String, String>? = null
    private var offlineTranslator: Translator? = null

    private val ocrTileSemaphore = Semaphore(2)
    private var dirtyCacheWrites = 0

    private val textCache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 2500
    }

    private val mangaContexts = object : LinkedHashMap<Long, ArrayDeque<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ArrayDeque<String>>?): Boolean =
            size > 16
    }

    private val mangaLangVotes = ConcurrentHashMap<Long, ReaderTranslationPolisher.LanguageVoteTracker>()

    init {
        loadDiskTextCache()
    }

    private fun loadDiskTextCache() {
        val file = diskTextCacheFile ?: return
        if (!file.exists() || file.length() <= 2L) return
        val loaded = runCatching {
            diskJson.decodeFromString<Map<String, String>>(file.readText())
        }.getOrNull() ?: return
        synchronized(textCache) {
            textCache.putAll(loaded)
        }
    }

    private fun flushDiskTextCacheIfNeeded(force: Boolean = false) {
        val file = diskTextCacheFile ?: return
        val snapshot: Map<String, String> = synchronized(textCache) {
            if (!force && dirtyCacheWrites < 6) return
            dirtyCacheWrites = 0
            LinkedHashMap(textCache)
        }
        val _ = runCatching {
            file.parentFile?.let { val _ = it.mkdirs() }
            val tmp = File(file.parentFile ?: file.absoluteFile.parentFile, "${file.name}.tmp")
            tmp.writeText(diskJson.encodeToString(snapshot))
            val _ = tmp.renameTo(file)
        }
    }

    private fun resolvedAutoLang(mangaId: Long): TranslateSourceLang? {
        if (mangaId <= 0L) return null
        val tracker = mangaLangVotes[mangaId] ?: return null
        return tracker.lockedLanguage() ?: tracker.bestSoFar()
    }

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

    @Synchronized
    fun releaseIdleResources() {
        flushDiskTextCacheIfNeeded(force = true)
        val _ = runCatching { recognizer?.close() }
        recognizer = null
        activeOcrLang = null
        val _ = runCatching { offlineTranslator?.close() }
        offlineTranslator = null
        activeOfflinePair = null
    }

    suspend fun recognizeBubbles(
        bitmap: Bitmap,
        config: ReaderTranslateConfig,
        maxSmallBoosts: Int = 12,
    ): List<ReaderMergedBubble> {
        if (isBlankOrSpacerPage(bitmap)) return emptyList()

        var effectiveLang = config.sourceLang
        var raw: List<ReaderOcrElement>

        if (config.sourceLang == TranslateSourceLang.AUTO) {
            val tracker = if (config.mangaId > 0L) {
                mangaLangVotes.computeIfAbsent(config.mangaId) { ReaderTranslationPolisher.LanguageVoteTracker() }
            } else {
                null
            }
            val locked = tracker?.lockedLanguage()
            if (locked != null) {
                effectiveLang = locked
                raw = recognizeTiled(getRecognizer(effectiveLang), bitmap)
            } else {
                val jpProbe = recognizeTiled(getRecognizer(TranslateSourceLang.JAPANESE), bitmap)
                val jpTexts = jpProbe.map { it.text }
                val detected = ReaderTranslationPolisher.detectScriptLanguage(jpTexts)
                if (detected == TranslateSourceLang.JAPANESE || detected == TranslateSourceLang.CHINESE) {
                    effectiveLang = detected
                    raw = jpProbe
                    val _ = tracker?.recordPage(detected, ReaderTranslationPolisher.countScriptGlyphs(jpTexts))
                } else {
                    val krProbe = recognizeTiled(getRecognizer(TranslateSourceLang.KOREAN), bitmap)
                    val krTexts = krProbe.map { it.text }
                    val krDetected = ReaderTranslationPolisher.detectScriptLanguage(krTexts)
                    if (krDetected == TranslateSourceLang.KOREAN) {
                        effectiveLang = TranslateSourceLang.KOREAN
                        raw = krProbe
                        val _ = tracker?.recordPage(krDetected, ReaderTranslationPolisher.countScriptGlyphs(krTexts))
                    } else {
                        effectiveLang = detected ?: tracker?.bestSoFar() ?: TranslateSourceLang.AUTO
                        raw = if (jpProbe.size >= krProbe.size) jpProbe else krProbe
                    }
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
            sfxMode = effectiveConfig.sfxMode,
        )
        if (effectiveConfig.smallTextBoost && maxSmallBoosts > 0) {
            val client = getRecognizer(effectiveConfig.sourceLang)
            if (merged.isNotEmpty()) {
                merged = refineSmallBubbles(
                    client,
                    bitmap,
                    merged,
                    effectiveConfig,
                    maxSmallBoosts,
                )
            }
            // Missed-bubble fallback scan: recover high-contrast enclosed bubbles ML Kit skipped on pass 1
            if (maxSmallBoosts >= 6 && merged.size < 18) {
                val recovered = recoverMissedBubbles(client, bitmap, merged, effectiveConfig)
                if (recovered.isNotEmpty()) {
                    merged = merged + recovered
                }
            }
        }

        // True panel-gutter reading order (top-to-bottom, right-to-left for manga; LTR for webtoons)
        return ReaderPanelOrderer.orderBubbles(
            bubbles = merged,
            imageWidth = bitmap.width,
            imageHeight = bitmap.height,
            rightToLeft = effectiveConfig.sourceLang.rightToLeft,
            bitmap = bitmap,
        )
    }

    /**
     * Ultra-fast (<0.5ms) luminance variance check on a 24x24 stride grid to skip empty
     * black/white webtoon spacer strips without wasting ML Kit OCR cycles.
     */
    private fun isBlankOrSpacerPage(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 24 || h < 24) return true
        val stepX = max(1, w / 24)
        val stepY = max(1, h / 24)
        var minL = 255
        var maxL = 0
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                val c = bitmap.getPixel(x, y)
                val lum = (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8
                if (lum < minL) minL = lum
                if (lum > maxL) maxL = lum
                if (maxL - minL >= 32) return false
                x += stepX
            }
            y += stepY
        }
        return (maxL - minL) < 24
    }

    private suspend fun recognizeTiled(client: TextRecognizer, bitmap: Bitmap): List<ReaderOcrElement> {
        val w = bitmap.width
        val h = bitmap.height

        val tileSpecs: List<Rect> = when {
            h > w * 2.2f && h >= 2600 -> {
                val bandHeight = min(h, max(1650, (w * 1.9f).toInt()))
                val overlap = (bandHeight * 0.16f).toInt().coerceAtLeast(180)
                val step = (bandHeight - overlap).coerceAtLeast(400)
                val list = ArrayList<Rect>()
                var sY = 0
                var count = 0
                while (sY < h && count < 14) {
                    val eY = min(h, sY + bandHeight)
                    list.add(Rect(0, sY, w, eY.coerceAtLeast(sY + 32).coerceAtMost(h)))
                    if (eY >= h) break
                    sY += step
                    count++
                }
                list
            }
            h > w * 1.85f && h >= 1600 -> listOf(
                Rect(0, 0, w, (h * 0.38f).toInt()),
                Rect(0, (h * 0.31f).toInt(), w, (h * 0.69f).toInt()),
                Rect(0, (h * 0.62f).toInt(), w, h),
            )
            h > w * 1.2f && h >= 1000 -> listOf(
                Rect(0, 0, w, (h * 0.55f).toInt()),
                Rect(0, (h * 0.45f).toInt(), w, h),
            )
            w > h * 1.15f && w >= 1100 -> listOf(
                Rect(0, 0, (w * 0.55f).toInt(), h),
                Rect((w * 0.45f).toInt(), 0, w, h),
            )
            else -> return runTile(client, bitmap, 0, 0)
        }

        // Run tiles concurrently (max 2 parallel) for ~40% faster OCR on tall strips & spreads
        val results = coroutineScope {
            tileSpecs.map { rect ->
                async(Dispatchers.Default) {
                    ocrTileSemaphore.withPermit {
                        val cw = rect.width().coerceAtLeast(32).coerceAtMost(w - rect.left)
                        val ch = rect.height().coerceAtLeast(32).coerceAtMost(h - rect.top)
                        val tile = Bitmap.createBitmap(bitmap, rect.left, rect.top, cw, ch)
                        try {
                            runTile(client, tile, rect.left, rect.top)
                        } finally {
                            tile.recycle()
                        }
                    }
                }
            }.awaitAll()
        }

        var combined = emptyList<ReaderOcrElement>()
        for (els in results) {
            combined = if (combined.isEmpty()) els else deduplicate(combined, els)
        }
        return combined
    }

    /**
     * Stage-2 parallel re-OCR for small, dark-background, mid-grey, and dense vertical Japanese bubbles:
     * - Auto-levels & cleans halftone screentone
     * - Dual-pass normal/inverted consensus on ambiguous mid-grey bubbles (luma 95..155)
     * - Per-column vertical strip slicing when clean white column gutters exist in wide JP bubbles
     */
    private suspend fun refineSmallBubbles(
        client: TextRecognizer,
        bitmap: Bitmap,
        bubbles: List<ReaderMergedBubble>,
        config: ReaderTranslateConfig,
        maxBoosts: Int,
    ): List<ReaderMergedBubble> = coroutineScope {
        val boostIndices = ArrayList<Int>(maxBoosts)
        for (i in bubbles.indices) {
            if (boostIndices.size >= maxBoosts) break
            val b = bubbles[i]
            val minDim = min(b.width, b.height)
            val bgLuma = sampleBubbleBgLuma(bitmap, b)
            val needsBoost = minDim < 104 || b.width < 76 || b.height < 76 || bgLuma < 155
            if (needsBoost) boostIndices.add(i)
        }
        if (boostIndices.isEmpty()) return@coroutineScope bubbles

        val boostSet = boostIndices.toSet()
        bubbles.mapIndexed { idx, b ->
            if (idx !in boostSet) {
                async { b }
            } else {
                async(Dispatchers.Default) {
                    ocrTileSemaphore.withPermit {
                        refineSingleBubble(client, bitmap, b, config)
                    }
                }
            }
        }.awaitAll()
    }

    private suspend fun refineSingleBubble(
        client: TextRecognizer,
        bitmap: Bitmap,
        b: ReaderMergedBubble,
        config: ReaderTranslateConfig,
    ): ReaderMergedBubble {
        val minDim = min(b.width, b.height)
        val pad = max(14, (minDim * 0.28f).toInt())
        val crop = Rect(
            (b.left - pad).coerceIn(0, bitmap.width - 1),
            (b.top - pad).coerceIn(0, bitmap.height - 1),
            (b.right + pad).coerceIn(1, bitmap.width),
            (b.bottom + pad).coerceIn(1, bitmap.height),
        )
        if (crop.width() < 12 || crop.height() < 12) return b

        val scale = min(2.35f, 1400f / max(crop.width(), crop.height()).coerceAtLeast(1)).coerceAtLeast(1.25f)
        val dstW = (crop.width() * scale).roundToInt().coerceAtLeast(32)
        val dstH = (crop.height() * scale).roundToInt().coerceAtLeast(32)
        val boosted = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)

        val candidateText = try {
            Canvas(boosted).drawBitmap(bitmap, crop, Rect(0, 0, dstW, dstH), Paint(Paint.FILTER_BITMAP_FLAG))
            val medianLuma = enhanceCropForOcr(boosted, forceInvert = null)

            // If ambiguous mid-grey bubble, run dual-pass consensus (normal vs inverted)
            val bestEls = if (medianLuma in 95..155) {
                val normalEls = runTile(client, boosted, 0, 0)
                val invertedBmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
                val invEls = try {
                    Canvas(
                        invertedBmp,
                    ).drawBitmap(bitmap, crop, Rect(0, 0, dstW, dstH), Paint(Paint.FILTER_BITMAP_FLAG))
                    val _ = enhanceCropForOcr(invertedBmp, forceInvert = true)
                    runTile(client, invertedBmp, 0, 0)
                } finally {
                    invertedBmp.recycle()
                }
                if (scriptCoherenceScore(invEls) > scriptCoherenceScore(normalEls)) invEls else normalEls
            } else {
                // Per-column vertical strip slicing for wide vertical Japanese bubbles
                val columnStrips = if (
                    config.sourceLang == TranslateSourceLang.JAPANESE &&
                    b.isVerticalOrigin &&
                    dstW >= 140 &&
                    dstH >= 140
                ) {
                    findVerticalColumnStrips(boosted)
                } else {
                    emptyList()
                }

                if (columnStrips.size in 2..4) {
                    val colEls = ArrayList<ReaderOcrElement>()
                    for ((cxStart, cxEnd) in columnStrips) {
                        val stripW = (cxEnd - cxStart).coerceAtLeast(24).coerceAtMost(dstW - cxStart)
                        val strip = Bitmap.createBitmap(boosted, cxStart, 0, stripW, dstH)
                        try {
                            colEls.addAll(runTile(client, strip, cxStart, 0))
                        } finally {
                            strip.recycle()
                        }
                    }
                    colEls
                } else {
                    runTile(client, boosted, 0, 0)
                }
            }

            var finalEls = bestEls
            // Slanted / tilted shout recovery: if upright OCR produced weak/garbled text, probe +-22 deg rotations
            val uprightScore = scriptCoherenceScore(finalEls)
            if (uprightScore < 5 && max(dstW, dstH) <= 900) {
                for (angle in floatArrayOf(-22f, 22f)) {
                    val rotEls = runRotatedProbe(client, boosted, angle)
                    val rotScore = scriptCoherenceScore(rotEls)
                    if (rotScore > scriptCoherenceScore(finalEls) + 2) {
                        finalEls = rotEls
                    }
                }
            }

            if (finalEls.isEmpty()) {
                ""
            } else {
                val scaledBack = finalEls.map { el ->
                    ReaderOcrElement(
                        text = el.text,
                        left = (el.left / scale).roundToInt(),
                        top = (el.top / scale).roundToInt(),
                        right = (el.right / scale).roundToInt(),
                        bottom = (el.bottom / scale).roundToInt(),
                    )
                }
                val remerged = ReaderBubbleMerger.merge(
                    rawElements = scaledBack,
                    sourceLang = config.sourceLang,
                    imageWidth = crop.width(),
                    imageHeight = crop.height(),
                    filterFurigana = config.filterFurigana,
                    filterSfx = false,
                    sfxMode = TranslateSfxMode.TRANSLATE,
                )
                val sep = if (config.sourceLang == TranslateSourceLang.KOREAN ||
                    config.sourceLang == TranslateSourceLang.AUTO
                ) {
                    " "
                } else {
                    ""
                }
                ReaderBubbleMerger.cleanText(remerged.joinToString(sep) { it.text }, config.sourceLang)
            }
        } finally {
            boosted.recycle()
        }

        val origGarbled = ReaderTranslationPolisher.isLikelyGarbledOcr(b.text, config.sourceLang)
        val candGarbled = ReaderTranslationPolisher.isLikelyGarbledOcr(candidateText, config.sourceLang)
        return if (candidateText.isNotEmpty() &&
            ((origGarbled && !candGarbled) || candidateText.length >= b.text.length)
        ) {
            b.copy(text = candidateText)
        } else {
            b
        }
    }

    private suspend fun runRotatedProbe(
        client: TextRecognizer,
        cropBitmap: Bitmap,
        degrees: Float,
    ): List<ReaderOcrElement> {
        val w = cropBitmap.width
        val h = cropBitmap.height
        val rotated = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(rotated)
            canvas.drawColor(Color.WHITE)
            canvas.rotate(degrees, w / 2f, h / 2f)
            canvas.drawBitmap(cropBitmap, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            runTile(client, rotated, 0, 0)
        } finally {
            rotated.recycle()
        }
    }

    /**
     * Fast downscaled connected-component pre-scanner for enclosed bright/dark bubbles with interior ink
     * that ML Kit missed completely on Pass 1 (e.g. dramatic white-on-black or cramped kanji bubbles).
     */
    private suspend fun recoverMissedBubbles(
        client: TextRecognizer,
        bitmap: Bitmap,
        existing: List<ReaderMergedBubble>,
        config: ReaderTranslateConfig,
    ): List<ReaderMergedBubble> {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 300 || h < 300 || h > w * 4) return emptyList()

        val gw = 72
        val gh = ((h.toFloat() / w) * gw).roundToInt().coerceIn(48, 130)
        val lumaGrid = IntArray(gw * gh)
        for (gy in 0 until gh) {
            val py = ((gy + 0.5f) * h / gh).toInt().coerceIn(0, h - 1)
            val row = gy * gw
            for (gx in 0 until gw) {
                val px = ((gx + 0.5f) * w / gw).toInt().coerceIn(0, w - 1)
                val c = bitmap.getPixel(px, py)
                lumaGrid[row + gx] = (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8
            }
        }

        // Look for compact enclosed dark blobs (white-on-black bubbles are ML Kit's #1 missed class)
        val visited = BooleanArray(gw * gh)
        val queue = IntArray(gw * gh)
        val candidates = ArrayList<Rect>(4)

        for (sy in 2 until gh - 2) {
            for (sx in 2 until gw - 2) {
                val startIdx = sy * gw + sx
                if (visited[startIdx] || lumaGrid[startIdx] > 42) continue
                var head = 0
                var tail = 0
                visited[startIdx] = true
                queue[tail++] = startIdx
                var minX = sx
                var maxX = sx
                var minY = sy
                var maxY = sy
                var touchesEdge = false
                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % gw
                    val cy = cur / gw
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy
                    if (cx == 0 || cx == gw - 1 || cy == 0 || cy == gh - 1) touchesEdge = true
                    val neighbors = intArrayOf(cur - 1, cur + 1, cur - gw, cur + gw)
                    for (nb in neighbors) {
                        if (nb in lumaGrid.indices && !visited[nb] && lumaGrid[nb] <= 52) {
                            val ncx = nb % gw
                            if (abs(ncx - cx) <= 1) {
                                visited[nb] = true
                                queue[tail++] = nb
                            }
                        }
                    }
                }
                val bwCells = maxX - minX + 1
                val bhCells = maxY - minY + 1
                if (touchesEdge || bwCells !in 5..(gw / 2) || bhCells !in 6..(gh / 2)) continue
                val boxArea = bwCells * bhCells
                val fillRatio = tail.toFloat() / boxArea
                if (fillRatio !in 0.42f..0.92f) continue

                // Must have bright white interior pixels (text ink inside dark bubble!)
                var brightInterior = 0
                for (gy in minY + 1 until maxY) {
                    val rOff = gy * gw
                    for (gx in minX + 1 until maxX) {
                        if (lumaGrid[rOff + gx] >= 165) brightInterior++
                    }
                }
                if (brightInterior < 2 || brightInterior > boxArea * 0.45f) continue

                val imgRect = Rect(
                    (minX * w / gw).coerceIn(0, w - 1),
                    (minY * h / gh).coerceIn(0, h - 1),
                    ((maxX + 1) * w / gw).coerceIn(1, w),
                    ((maxY + 1) * h / gh).coerceIn(1, h),
                )
                val overlapsExisting = existing.any { b ->
                    max(0, min(b.right, imgRect.right) - max(b.left, imgRect.left)) > 0 &&
                        max(0, min(b.bottom, imgRect.bottom) - max(b.top, imgRect.top)) > 0
                }
                if (!overlapsExisting) {
                    candidates.add(imgRect)
                    if (candidates.size >= 3) break
                }
            }
            if (candidates.size >= 3) break
        }
        if (candidates.isEmpty()) return emptyList()

        val recovered = ArrayList<ReaderMergedBubble>(candidates.size)
        for (rect in candidates) {
            val scale = min(2.2f, 1100f / max(rect.width(), rect.height()).coerceAtLeast(1)).coerceAtLeast(1.25f)
            val dstW = (rect.width() * scale).roundToInt().coerceAtLeast(32)
            val dstH = (rect.height() * scale).roundToInt().coerceAtLeast(32)
            val cropBmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
            val foundEls = try {
                Canvas(cropBmp).drawBitmap(bitmap, rect, Rect(0, 0, dstW, dstH), Paint(Paint.FILTER_BITMAP_FLAG))
                val _ = enhanceCropForOcr(cropBmp, forceInvert = true)
                runTile(client, cropBmp, 0, 0)
            } finally {
                cropBmp.recycle()
            }
            if (foundEls.isEmpty() || scriptCoherenceScore(foundEls) < 4) continue
            val scaledBack = foundEls.map { el ->
                ReaderOcrElement(
                    text = el.text,
                    left = rect.left + (el.left / scale).roundToInt(),
                    top = rect.top + (el.top / scale).roundToInt(),
                    right = rect.left + (el.right / scale).roundToInt(),
                    bottom = rect.top + (el.bottom / scale).roundToInt(),
                )
            }
            val mergedCand = ReaderBubbleMerger.merge(
                rawElements = scaledBack,
                sourceLang = config.sourceLang,
                imageWidth = w,
                imageHeight = h,
                filterFurigana = config.filterFurigana,
                filterSfx = config.filterSfx,
                sfxMode = config.sfxMode,
            ).filter { !ReaderTranslationPolisher.isLikelyGarbledOcr(it.text, config.sourceLang) }
            recovered.addAll(mergedCand)
        }
        return recovered
    }

    /**
     * Detects clean white vertical gutters between Japanese text columns using 1D horizontal ink projection.
     */
    private fun findVerticalColumnStrips(bitmap: Bitmap): List<Pair<Int, Int>> {
        val w = bitmap.width
        val h = bitmap.height
        val rowStart = (h * 0.12f).toInt()
        val rowEnd = (h * 0.88f).toInt()
        val sampleH = (rowEnd - rowStart).coerceAtLeast(1)
        val colInk = IntArray(w)
        val rowBuf = IntArray(w)
        var y = rowStart
        while (y < rowEnd) {
            bitmap.getPixels(rowBuf, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                if (Color.red(rowBuf[x]) < 145) colInk[x]++
            }
            y += 2
        }

        val threshold = max(1, (sampleH / 2) / 28)
        val strips = ArrayList<Pair<Int, Int>>()
        var inCol = false
        var start = 0
        var emptyRun = 0
        val minGap = max(8, w / 28)

        for (x in 0 until w) {
            val hasInk = colInk[x] > threshold
            if (hasInk) {
                if (!inCol) {
                    start = x
                    inCol = true
                }
                emptyRun = 0
            } else if (inCol) {
                emptyRun++
                if (emptyRun >= minGap) {
                    val end = x - emptyRun + 1
                    if (end - start >= 24) {
                        strips.add((start - 6).coerceAtLeast(0) to (end + 6).coerceAtMost(w))
                    }
                    inCol = false
                    emptyRun = 0
                }
            }
        }
        if (inCol && w - start >= 24) {
            strips.add((start - 6).coerceAtLeast(0) to w)
        }
        return strips
    }

    private fun scriptCoherenceScore(elements: List<ReaderOcrElement>): Int {
        var score = 0
        for (el in elements) {
            for (ch in el.text) {
                score += when (ch.code) {
                    in 0x3040..0x30FF, in 0x4E00..0x9FFF, in 0xAC00..0xD7AF -> 3
                    in 0x0041..0x005A, in 0x0061..0x007A -> 2
                    in 0x0030..0x0039 -> 1
                    else -> 0
                }
            }
        }
        return score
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
     * Stretches local luminance (4th..94th percentile), flattens halftone screentone dots,
     * and auto-inverts dark bubbles to black-on-white. Returns median crop luminance.
     */
    private fun enhanceCropForOcr(bitmap: Bitmap, forceInvert: Boolean?): Int {
        val w = bitmap.width
        val h = bitmap.height
        val total = w * h
        if (total < 64 || total > 2_000_000) return 200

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
        val shouldInvert = forceInvert ?: (pMedian < 108)
        val isNoisyScreentone = highFreqTransitions > total * 0.16f

        if (isNoisyScreentone && w >= 5 && h >= 5) {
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
            val boosted = when {
                stretched > 218 -> 255
                stretched < 38 -> 0
                else -> ((stretched - 128) * 1.18f + 128f).roundToInt().coerceIn(0, 255)
            }
            val finalLuma = if (shouldInvert) 255 - boosted else boosted
            pixels[i] = Color.rgb(finalLuma, finalLuma, finalLuma)
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return pMedian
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
     * Translates a page's bubbles with SFX dictionary short-circuiting, selective Hybrid Vision AI,
     * glossary locking, and transparent engine/fallback reporting.
     */
    suspend fun translateBubbles(
        bitmap: Bitmap,
        bubbles: List<ReaderMergedBubble>,
        config: ReaderTranslateConfig,
        allowVisionUpload: Boolean = true,
    ): TranslationBatchResult = withContext(Dispatchers.IO) {
        if (bubbles.isEmpty()) return@withContext TranslationBatchResult(emptyList(), config.engine.label)

        val effectiveSource = if (config.sourceLang == TranslateSourceLang.AUTO && config.mangaId > 0L) {
            resolvedAutoLang(config.mangaId) ?: config.sourceLang
        } else {
            config.sourceLang
        }
        val resolvedConfig = if (effectiveSource != config.sourceLang) {
            config.copy(sourceLang = effectiveSource)
        } else {
            config
        }
        val texts = bubbles.map { it.text }
        if (resolvedConfig.sourceLang.code == resolvedConfig.targetLang.code) {
            return@withContext TranslationBatchResult(texts, resolvedConfig.engine.label)
        }

        // Pre-resolve iconic Japanese/Korean SFX via instant local dictionary (0 ms, crisp comic text)
        val out = arrayOfNulls<String>(bubbles.size)
        val remainingIndices = ArrayList<Int>(bubbles.size)
        for (i in bubbles.indices) {
            val b = bubbles[i]
            val dictHit = if (
                resolvedConfig.targetLang == TranslateTargetLang.ENGLISH &&
                resolvedConfig.sfxMode != TranslateSfxMode.SKIP &&
                (b.isSfx || b.text.length <= 6)
            ) {
                ReaderSfxDictionary.lookup(b.text, resolvedConfig.sourceLang)
            } else {
                null
            }
            if (dictHit != null && b.isSfx) {
                out[i] = dictHit
            } else {
                remainingIndices.add(i)
            }
        }
        if (remainingIndices.isEmpty()) {
            return@withContext TranslationBatchResult(
                out.mapIndexed { idx, v -> v ?: texts[idx] },
                "SFX Dict",
            )
        }

        val remBubbles = remainingIndices.map { bubbles[it] }
        val remTexts = remainingIndices.map { texts[it] }

        val useHonorificDefaults =
            resolvedConfig.honorificMode == TranslateHonorificMode.KEEP &&
                resolvedConfig.sourceLang == TranslateSourceLang.JAPANESE &&
                resolvedConfig.targetLang == TranslateTargetLang.ENGLISH
        val glossaryEntries = ReaderGlossaryProcessor.parseEntries(
            resolvedConfig.glossary,
            resolvedConfig.mangaGlossary,
            includeHonorificDefaults = useHonorificDefaults,
        )

        // Selective Hybrid Vision AI: save user API quota on simple 1-2 bubble clean pages;
        // escalate dense, tiny, or OCR-garbled pages to Vision AI.
        val shouldUseVision = allowVisionUpload &&
            resolvedConfig.effectiveVisionMode &&
            (!resolvedConfig.hybridVision || shouldTriggerHybridVision(remBubbles, resolvedConfig.sourceLang))

        if (shouldUseVision) {
            val recent = getRecentContext(resolvedConfig.mangaId)
            val visionResult = runCatching {
                val annotatedBase64 = encodeAnnotatedPageJpeg(bitmap, remBubbles)
                when (resolvedConfig.engine) {
                    TranslateEngine.GEMINI ->
                        translateGeminiVision(annotatedBase64, remTexts, resolvedConfig, glossaryEntries, recent)
                    TranslateEngine.OPENAI, TranslateEngine.LOCAL_OLLAMA ->
                        translateOpenAiVision(annotatedBase64, remTexts, resolvedConfig, glossaryEntries, recent)
                    else -> null
                }
            }.getOrNull()

            if (visionResult != null && visionResult.size == remTexts.size) {
                val polished = ReaderGlossaryProcessor.restoreTerms(
                    visionResult,
                    ReaderGlossaryProcessor.LockedBatch(visionResult, emptyMap()),
                    glossaryEntries,
                ).map { ReaderTranslationPolisher.polish(it, resolvedConfig.targetLang) }
                recordContext(resolvedConfig.mangaId, polished)
                for (k in remainingIndices.indices) out[remainingIndices[k]] = polished[k]
                return@withContext TranslationBatchResult(
                    out.mapIndexed { idx, v -> v ?: texts[idx] },
                    "${resolvedConfig.engine.label} Vision",
                )
            }
        }

        val batchRes = translateBatch(remTexts, resolvedConfig)
        for (k in remainingIndices.indices) out[remainingIndices[k]] = batchRes.translations[k]
        TranslationBatchResult(
            out.mapIndexed { idx, v -> v ?: texts[idx] },
            batchRes.engineLabel,
        )
    }

    /**
     * Multi-page batched LLM translation for chapter batch mode:
     * Packs 2-3 consecutive pages (up to 36 bubbles) into a single prompt for cross-page
     * dialogue continuity and ~50% fewer API round-trips.
     */
    suspend fun translateMultiPageBatch(
        pagesBubbles: List<List<ReaderMergedBubble>>,
        config: ReaderTranslateConfig,
    ): Pair<List<List<String>>, String> = withContext(Dispatchers.IO) {
        if (pagesBubbles.isEmpty()) return@withContext emptyList<List<String>>() to config.engine.label
        val allFlatTexts = ArrayList<String>()
        val pageCounts = IntArray(pagesBubbles.size)
        val sfxOverrides = HashMap<Int, String>()
        val resolvedLang = if (config.sourceLang == TranslateSourceLang.AUTO && config.mangaId > 0L) {
            resolvedAutoLang(config.mangaId) ?: config.sourceLang
        } else {
            config.sourceLang
        }
        val resolvedConfig = if (resolvedLang != config.sourceLang) config.copy(sourceLang = resolvedLang) else config

        var flatIdx = 0
        for (p in pagesBubbles.indices) {
            val bubbles = pagesBubbles[p]
            pageCounts[p] = bubbles.size
            for (b in bubbles) {
                val dictHit = if (
                    resolvedConfig.targetLang == TranslateTargetLang.ENGLISH &&
                    resolvedConfig.sfxMode != TranslateSfxMode.SKIP &&
                    b.isSfx
                ) {
                    ReaderSfxDictionary.lookup(b.text, resolvedConfig.sourceLang)
                } else {
                    null
                }
                if (dictHit != null) sfxOverrides[flatIdx] = dictHit
                allFlatTexts.add(b.text)
                flatIdx++
            }
        }

        val nonSfxIndices = allFlatTexts.indices.filter { !sfxOverrides.containsKey(it) }
        val nonSfxTexts = nonSfxIndices.map { allFlatTexts[it] }
        val batchRes = if (nonSfxTexts.isNotEmpty()) {
            translateBatch(nonSfxTexts, resolvedConfig)
        } else {
            TranslationBatchResult(emptyList(), "SFX Dict")
        }

        val mergedFlat = Array(allFlatTexts.size) { idx -> sfxOverrides[idx] ?: allFlatTexts[idx] }
        for (k in nonSfxIndices.indices) {
            mergedFlat[nonSfxIndices[k]] = batchRes.translations.getOrElse(k) { nonSfxTexts[k] }
        }

        val perPage = ArrayList<List<String>>(pagesBubbles.size)
        var cursor = 0
        for (cnt in pageCounts) {
            perPage.add(List(cnt) { offset -> mergedFlat[cursor + offset] })
            cursor += cnt
        }
        perPage to batchRes.engineLabel
    }

    /**
     * Auto-Glossary Name & Term Extractor (uses user's configured LLM or Local Ollama LAN).
     * Scans raw dialogue lines from the current chapter and proposes clean `Original=English` pairs.
     */
    suspend fun extractGlossarySuggestions(
        rawTexts: List<String>,
        config: ReaderTranslateConfig,
    ): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val uniqueLines = rawTexts.map { it.trim() }.filter { it.length >= 2 }.distinct().take(60)
        if (uniqueLines.isEmpty()) return@withContext emptyList()
        val isLlm = config.engine == TranslateEngine.GEMINI ||
            config.engine == TranslateEngine.OPENAI ||
            config.engine == TranslateEngine.LOCAL_OLLAMA
        if (!isLlm) return@withContext emptyList()
        if (config.engine.requiresUserApiKey && config.apiKey.isBlank()) return@withContext emptyList()

        val prompt = buildString {
            append(
                "Extract recurring character names, titles, locations, or special move names from these manga lines.\n",
            )
            append("Return ONLY a JSON array of [original, english] string pairs (max 15 entries), e.g. ")
            append("[[\"五条悟\",\"Gojo Satoru\"],[\"領域展開\",\"Domain Expansion\"]].\n")
            append("Lines: ").append(JSONArray(uniqueLines).toString())
        }

        val rawResponse = runCatching {
            when (config.engine) {
                TranslateEngine.GEMINI -> {
                    val key = config.apiKey.trim()
                    val model = config.apiModel.trim().ifEmpty { "gemini-2.0-flash" }
                    val endpoint =
                        "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
                    val payload = JSONObject().apply {
                        put(
                            "contents",
                            JSONArray().put(
                                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))),
                            ),
                        )
                        put(
                            "generationConfig",
                            JSONObject().put("temperature", 0.1).put("responseMimeType", "application/json"),
                        )
                    }
                    val body = postJson(endpoint, payload.toString(), emptyMap(), useVisionClient = true)
                    JSONObject(body)
                        .getJSONArray("candidates").getJSONObject(0)
                        .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                        .getString("text")
                }
                TranslateEngine.OPENAI, TranslateEngine.LOCAL_OLLAMA -> {
                    val isLocal = config.engine == TranslateEngine.LOCAL_OLLAMA
                    val key = config.apiKey.trim()
                    val defaultBase = if (isLocal) "http://192.168.1.100:11434/v1" else "https://api.openai.com/v1"
                    val defaultModel = if (isLocal) "qwen2.5:7b" else "gpt-4o-mini"
                    val base = config.apiBaseUrl.trim().ifEmpty { defaultBase }.trimEnd('/')
                    val model = config.apiModel.trim().ifEmpty { defaultModel }
                    val payload = JSONObject().apply {
                        put("model", model)
                        put("temperature", 0.1)
                        put(
                            "messages",
                            JSONArray().put(JSONObject().put("role", "user").put("content", prompt)),
                        )
                    }
                    val headers = if (key.isNotEmpty()) mapOf("Authorization" to "Bearer $key") else emptyMap()
                    val body = postJson("$base/chat/completions", payload.toString(), headers, useVisionClient = true)
                    JSONObject(body)
                        .getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getString("content")
                }
            }
        }.getOrDefault("")

        parseGlossaryPairs(rawResponse)
    }

    private fun parseGlossaryPairs(raw: String): List<Pair<String, String>> {
        val s = raw.indexOf('[')
        val e = raw.lastIndexOf(']')
        if (s == -1 || e <= s) return emptyList()
        return runCatching {
            val arr = JSONArray(raw.substring(s, e + 1))
            val out = ArrayList<Pair<String, String>>()
            for (i in 0 until arr.length()) {
                val pair = arr.optJSONArray(i) ?: continue
                if (pair.length() < 2) continue
                val src = pair.optString(0, "").trim()
                val dst = pair.optString(1, "").trim()
                if (src.isNotEmpty() && dst.isNotEmpty() && src != dst) {
                    out.add(src to dst)
                }
            }
            out.distinctBy { it.first }.take(15)
        }.getOrDefault(emptyList())
    }

    private fun shouldTriggerHybridVision(
        bubbles: List<ReaderMergedBubble>,
        sourceLang: TranslateSourceLang,
    ): Boolean {
        if (bubbles.size >= 3) return true
        if (bubbles.any { it.text.length <= 3 || it.width < 60 || it.height < 60 }) return true
        if (bubbles.any { ReaderTranslationPolisher.isLikelyGarbledOcr(it.text, sourceLang) }) return true
        return false
    }

    suspend fun translateBatch(
        texts: List<String>,
        config: ReaderTranslateConfig,
    ): TranslationBatchResult = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext TranslationBatchResult(emptyList(), config.engine.label)
        val effectiveSource = if (config.sourceLang == TranslateSourceLang.AUTO && config.mangaId > 0L) {
            resolvedAutoLang(config.mangaId) ?: config.sourceLang
        } else {
            config.sourceLang
        }
        val resolvedConfig = if (effectiveSource != config.sourceLang) {
            config.copy(sourceLang = effectiveSource)
        } else {
            config
        }
        if (resolvedConfig.sourceLang.code == resolvedConfig.targetLang.code) {
            return@withContext TranslationBatchResult(texts, resolvedConfig.engine.label)
        }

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

        var usedLabel = resolvedConfig.engine.label
        if (misses.isNotEmpty()) {
            val uniqueTexts = misses.values.map { texts[it.first()] }
            val recent = getRecentContext(resolvedConfig.mangaId)

            val chain = translateWithFallbackChain(uniqueTexts, resolvedConfig, glossaryEntries, recent)
            usedLabel = chain.engineLabel
            val translated = chain.translations.map { ReaderTranslationPolisher.polish(it, resolvedConfig.targetLang) }

            synchronized(textCache) {
                var k = 0
                for (indices in misses.values) {
                    val orig = texts[indices.first()]
                    val tx = translated.getOrElse(k) { orig }
                    for (idx in indices) results[idx] = tx
                    textCache[cacheKey(resolvedConfig, glossarySig, orig)] = tx
                    dirtyCacheWrites++
                    k++
                }
            }
            flushDiskTextCacheIfNeeded(force = false)
        }

        val finalList = results.mapIndexed { idx, v -> v ?: texts[idx] }
        recordContext(resolvedConfig.mangaId, finalList)
        TranslationBatchResult(finalList, usedLabel)
    }

    data class ApiKeyTestResult(
        val ok: Boolean,
        val message: String,
        val latencyMs: Long,
    )

    suspend fun testApiKey(config: ReaderTranslateConfig): ApiKeyTestResult = withContext(Dispatchers.IO) {
        if (config.engine == TranslateEngine.FREE_ONLINE || config.engine == TranslateEngine.OFFLINE_MLKIT) {
            return@withContext ApiKeyTestResult(true, "${config.engine.label} needs no API key", 0L)
        }
        val isCustomDeepLx = config.engine == TranslateEngine.DEEPL && config.apiBaseUrl.isNotBlank()
        if (config.engine.requiresUserApiKey && !isCustomDeepLx && config.apiKey.isBlank()) {
            return@withContext ApiKeyTestResult(false, "Enter your ${config.engine.label} API key first", 0L)
        }
        val started = System.currentTimeMillis()
        val sample = listOf("こんにちは")
        val result = runCatching {
            when (config.engine) {
                TranslateEngine.GEMINI -> translateGemini(sample, config, emptyList(), emptyList())
                TranslateEngine.OPENAI, TranslateEngine.LOCAL_OLLAMA ->
                    translateOpenAi(sample, config, emptyList(), emptyList())
                TranslateEngine.DEEPL -> translateDeepL(sample, config)
                TranslateEngine.FREE_ONLINE, TranslateEngine.OFFLINE_MLKIT -> sample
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

    private suspend fun translateWithFallbackChain(
        uniqueTexts: List<String>,
        config: ReaderTranslateConfig,
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
        recent: List<String>,
    ): TranslationBatchResult {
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
                TranslateEngine.OPENAI, TranslateEngine.LOCAL_OLLAMA -> {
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

        if (primary != null && primary.size == uniqueTexts.size) {
            return TranslationBatchResult(primary, config.engine.label)
        }

        if (config.engine != TranslateEngine.FREE_ONLINE) {
            val freeFallback = runCatching {
                translateFreeOnlineWithGlossary(uniqueTexts, config, glossaryEntries)
            }.getOrNull()
            if (freeFallback != null && freeFallback.size == uniqueTexts.size) {
                return TranslationBatchResult(freeFallback, "${config.engine.label} → Free")
            }
        }

        if (config.engine != TranslateEngine.OFFLINE_MLKIT) {
            val offlineFallback = runCatching {
                translateOfflineMlKitWithGlossary(uniqueTexts, config, glossaryEntries)
            }.getOrNull()
            if (offlineFallback != null && offlineFallback.size == uniqueTexts.size) {
                return TranslationBatchResult(offlineFallback, "${config.engine.label} → Offline")
            }
        }

        return TranslationBatchResult(uniqueTexts, "Original (fallback)")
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
        synchronized(textCache) {
            textCache.clear()
            dirtyCacheWrites = 0
        }
        synchronized(mangaContexts) { mangaContexts.clear() }
        mangaLangVotes.clear()
        val _ = runCatching { diskTextCacheFile?.delete() }
    }

    private fun getRecentContext(mangaId: Long): List<String> = synchronized(mangaContexts) {
        mangaContexts[mangaId]?.toList().orEmpty()
    }

    private fun recordContext(mangaId: Long, lines: List<String>) {
        synchronized(mangaContexts) {
            val deque = mangaContexts.getOrPut(mangaId) { ArrayDeque(24) }
            for (line in lines) {
                if (line.length >= 2) {
                    if (deque.size >= 24) deque.removeFirst()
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

    private fun translateGoogleGtx(text: String, sl: String, tl: String): String {
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t"
        val formBody = ("q=" + URLEncoder.encode(text, "UTF-8")).toRequestBody(FORM_MEDIA_TYPE)
        val req = Request.Builder()
            .url(url)
            .post(formBody)
            .header("User-Agent", "Mozilla/5.0")
            .build()
        val response = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body.string()
        }
        val sentences = JSONArray(response).getJSONArray(0)
        val sb = StringBuilder(text.length * 2)
        for (i in 0 until sentences.length()) {
            val piece = sentences.optJSONArray(i)?.optString(0, "").orEmpty()
            if (piece.isNotEmpty() && piece != "null") sb.append(piece)
        }
        return sb.toString().trim().ifEmpty { text }
    }

    private fun translateGoogleDictEndpoint(text: String, sl: String, tl: String): String {
        val url = "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$sl&tl=$tl"
        val formBody = ("q=" + URLEncoder.encode(text, "UTF-8")).toRequestBody(FORM_MEDIA_TYPE)
        val req = Request.Builder()
            .url(url)
            .post(formBody)
            .header("User-Agent", "Mozilla/5.0")
            .build()
        val response = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body.string()
        }
        val arr = JSONArray(response)
        val first = arr.opt(0)
        return when (first) {
            is String -> first.trim().ifEmpty { text }
            is JSONArray -> first.optString(0, text).trim().ifEmpty { text }
            else -> text
        }
    }

    private fun translateLingvaFallback(text: String, sl: String, tl: String): String {
        val encoded = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
        val req = Request.Builder()
            .url("https://lingva.ml/api/v1/$sl/$tl/$encoded")
            .get()
            .header("User-Agent", "Mozilla/5.0")
            .build()
        val response = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body.string()
        }
        return JSONObject(response).optString("translation", text).trim().ifEmpty { text }
    }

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
            val _ = preview.compress(Bitmap.CompressFormat.JPEG, 76, baos)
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
        val body = postJson(endpoint, payload.toString(), emptyMap(), useVisionClient = true)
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
        val isLocal = config.engine == TranslateEngine.LOCAL_OLLAMA
        val key = config.apiKey.trim()
        if (!isLocal) require(key.isNotEmpty())
        val defaultBase = if (isLocal) "http://192.168.1.100:11434/v1" else "https://api.openai.com/v1"
        val defaultModel = if (isLocal) "qwen2.5vl:7b" else "gpt-4o-mini"
        val base = config.apiBaseUrl.trim().ifEmpty { defaultBase }.trimEnd('/')
        val model = config.apiModel.trim().ifEmpty { defaultModel }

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
        val headers = if (key.isNotEmpty()) mapOf("Authorization" to "Bearer $key") else emptyMap()
        val body = postJson("$base/chat/completions", payload.toString(), headers, useVisionClient = true)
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
        val isLocal = config.engine == TranslateEngine.LOCAL_OLLAMA
        val key = config.apiKey.trim()
        if (!isLocal) require(key.isNotEmpty())
        val defaultBase = if (isLocal) "http://192.168.1.100:11434/v1" else "https://api.openai.com/v1"
        val defaultModel = if (isLocal) "qwen2.5:7b" else "gpt-4o-mini"
        val base = config.apiBaseUrl.trim().ifEmpty { defaultBase }.trimEnd('/')
        val model = config.apiModel.trim().ifEmpty { defaultModel }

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
        val headers = if (key.isNotEmpty()) mapOf("Authorization" to "Bearer $key") else emptyMap()
        val body = postJson("$base/chat/completions", payload.toString(), headers, useVisionClient = isLocal)
        val txt = JSONObject(body)
            .getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content")
        return parseJsonArray(txt, texts)
    }

    private fun translateDeepL(texts: List<String>, config: ReaderTranslateConfig): List<String> {
        val key = config.apiKey.trim()
        val customUrl = config.apiBaseUrl.trim()
        val isDeepLx = customUrl.isNotEmpty() && key.isEmpty()
        if (!isDeepLx) require(key.isNotEmpty())

        if (isDeepLx) {
            // Self-hosted DeepLX protocol: POST {"text": "...", "source_lang": "JA", "target_lang": "EN"}
            val joined = texts.joinToString(BATCH_DELIM)
            val payload = JSONObject().apply {
                put("text", joined)
                put("target_lang", config.targetLang.code.uppercase())
                if (config.sourceLang != TranslateSourceLang.AUTO) {
                    put("source_lang", config.sourceLang.code.uppercase())
                }
            }
            val body = postJson(customUrl, payload.toString(), emptyMap())
            val translated = JSONObject(body).optString("data", "").trim()
            if (translated.isNotEmpty()) {
                val parts = translated.split(SPLIT_REGEX).map { it.trim() }
                if (parts.size == texts.size) return parts
            }
            return texts.map { item ->
                val p = JSONObject().apply {
                    put("text", item)
                    put("target_lang", config.targetLang.code.uppercase())
                    if (config.sourceLang != TranslateSourceLang.AUTO) {
                        put("source_lang", config.sourceLang.code.uppercase())
                    }
                }
                val b = postJson(customUrl, p.toString(), emptyMap())
                JSONObject(b).optString("data", item).trim().ifEmpty { item }
            }
        }

        val endpoint = customUrl.ifEmpty {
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
    ): String = buildString(380) {
        append("Translate these manga bubbles (in reading order) from ").append(config.sourceLang.label)
            .append(" to concise, natural ").append(config.targetLang.label)
            .append(
                " comic dialogue. If adjacent bubbles split one sentence, keep the phrasing flowing naturally " +
                    "across them. ",
            )
            .append("Return ONLY a JSON array of ").append(texts.size).append(" strings.\n")
        append("Honorifics: ").append(config.honorificMode.promptRule).append('\n')
        append("Tone: ").append(config.tonePreset.promptRule).append('\n')
        val glossaryStr = ReaderGlossaryProcessor.formatForPrompt(glossaryEntries)
        if (glossaryStr.isNotEmpty()) append("Glossary (strict): ").append(glossaryStr.take(480)).append('\n')
        if (recent.isNotEmpty()) {
            append("Previous lines in this series: ").append(recent.takeLast(14).joinToString(" | ").take(480))
                .append('\n')
        }
        append("Input: ").append(JSONArray(texts).toString())
    }

    private fun buildVisionMangaPrompt(
        ocrDrafts: List<String>,
        config: ReaderTranslateConfig,
        glossaryEntries: List<ReaderGlossaryProcessor.GlossaryEntry>,
        recent: List<String>,
    ): String = buildString(480) {
        append("This manga page has ").append(ocrDrafts.size)
            .append(" red numbered boxes [1..").append(ocrDrafts.size).append("] in reading order.\n")
        append("Read the ACTUAL ").append(config.sourceLang.label)
            .append(" text inside each numbered box directly from the image (correcting any OCR errors below), ")
            .append("use visual clues (speaker gender, emotion, shouting vs. whisper, narration, split-bubble flow) ")
            .append(
                "and translate into concise, natural ",
            ).append(config.targetLang.label).append(" manga lettering.\n")
        append("Honorifics: ").append(config.honorificMode.promptRule).append('\n')
        append("Tone: ").append(config.tonePreset.promptRule).append('\n')
        val glossaryStr = ReaderGlossaryProcessor.formatForPrompt(glossaryEntries)
        if (glossaryStr.isNotEmpty()) append("Glossary (strict): ").append(glossaryStr.take(480)).append('\n')
        if (recent.isNotEmpty()) {
            append("Previous lines in this series: ").append(recent.takeLast(14).joinToString(" | ").take(480))
                .append('\n')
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
        useVisionClient: Boolean = false,
    ): String {
        val reqBuilder = Request.Builder()
            .url(urlString)
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val client = if (useVisionClient) visionHttpClient else httpClient
        return client.newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            body
        }
    }

    private fun cacheKey(config: ReaderTranslateConfig, glossarySig: Int, text: String): String =
        "${config.engine.id}|${config.honorificMode.id}|${config.tonePreset.id}|" +
            "${config.sourceLang.code}->${config.targetLang.code}|$glossarySig|${text.trim()}"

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
        private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        private const val BATCH_DELIM = "\n@@99@@\n"
        private val SPLIT_REGEX = Regex("\\s*@@\\s*99\\s*@@\\s*")
    }
}
