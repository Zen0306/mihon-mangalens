package eu.kanade.tachiyomi.ui.reader.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class ChapterTranslateProgress(
    val chapterName: String,
    val done: Int,
    val total: Int,
    val isRunning: Boolean,
)

@Serializable
data class SavedBubbleRecord(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isVerticalOrigin: Boolean,
    val originalText: String,
    val translatedText: String,
)

@Serializable
data class PageTranslationMetadata(
    val pageIndex: Int,
    val engineLabel: String,
    val bubbles: List<SavedBubbleRecord>,
)

/**
 * Native Mihon Reader page translator & redrawer injected into ReaderActivity.
 * - Intercepts page image buffers/streams before display in Pager, Webtoon, and WebGPU viewers
 * - Supports 1-tap Raw Peek, per-page Bubble Editor instant re-render, and single-page re-translate
 * - Uses permanent offline storage for saved/edited chapters + 80 MB LRU temp cache
 * - Adaptive 3-page lookahead pre-translation with bounded concurrency and live status reporting
 */
@Inject
@SingleIn(AppScope::class)
class ReaderPageTranslator(
    private val context: Context,
    private val readerPreferences: ReaderPreferences,
) {

    private val engine = ReaderOcrAndTranslator()
    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val preloadSemaphore = Semaphore(2)
    private val inFlight = ConcurrentHashMap<String, Deferred<File?>>()
    private val activeForegroundCount = AtomicInteger(0)

    private val _peekRaw = MutableStateFlow(false)
    val peekRaw: StateFlow<Boolean> = _peekRaw.asStateFlow()

    private val _batchProgress = MutableStateFlow<ChapterTranslateProgress?>(null)
    val batchProgress: StateFlow<ChapterTranslateProgress?> = _batchProgress.asStateFlow()

    private val _activeStatus = MutableStateFlow<String?>(null)
    val activeStatus: StateFlow<String?> = _activeStatus.asStateFlow()

    private var batchJob: Job? = null
    private var preloadJob: Job? = null

    private val cacheDir: File by lazy {
        File(context.cacheDir, "mangalens_pages").apply { mkdirs() }
    }

    private val savedDir: File by lazy {
        File(context.filesDir, "mangalens_saved").apply { mkdirs() }
    }

    fun isEnabled(): Boolean = readerPreferences.autoTranslateEnabled.get() && !_peekRaw.value

    fun togglePeekRaw(): Boolean {
        val next = !_peekRaw.value
        _peekRaw.value = next
        return next
    }

    fun resetPeekRaw() {
        _peekRaw.value = false
    }

    fun currentConfig(mangaId: Long = 0L): ReaderTranslateConfig = ReaderTranslateConfig(
        enabled = readerPreferences.autoTranslateEnabled.get(),
        sourceLang = TranslateSourceLang.fromCode(readerPreferences.autoTranslateSourceLang.get()),
        targetLang = TranslateTargetLang.fromCode(readerPreferences.autoTranslateTargetLang.get()),
        engine = TranslateEngine.fromId(readerPreferences.autoTranslateEngine.get()),
        fontStyle = TranslateFontStyle.fromId(readerPreferences.autoTranslateFontStyle.get()),
        filterFurigana = readerPreferences.autoTranslateFilterFurigana.get(),
        filterSfx = readerPreferences.autoTranslateFilterSfx.get(),
        smallTextBoost = readerPreferences.autoTranslateSmallTextBoost.get(),
        allCaps = readerPreferences.autoTranslateAllCaps.get(),
        fontScalePercent = readerPreferences.autoTranslateFontScale.get(),
        apiKey = readerPreferences.autoTranslateApiKey.get(),
        apiModel = readerPreferences.autoTranslateApiModel.get(),
        apiBaseUrl = readerPreferences.autoTranslateApiBaseUrl.get(),
        glossary = readerPreferences.autoTranslateGlossary.get(),
        mangaGlossary = ReaderGlossaryProcessor.readMangaGlossary(
            readerPreferences.autoTranslateMangaGlossaries.get(),
            mangaId,
        ),
        honorificMode = TranslateHonorificMode.fromId(readerPreferences.autoTranslateHonorifics.get()),
        visionMode = readerPreferences.autoTranslateVisionMode.get(),
        mangaId = mangaId,
    )

    /**
     * Used by PagerPageHolder & WebtoonPageHolder.
     */
    suspend fun translateBufferIfEnabled(page: ReaderPage, rawBuffer: Buffer): BufferedSource {
        if (_peekRaw.value) return rawBuffer
        val mangaId = runCatching { page.chapter.chapter.mangaId }.getOrDefault(0L)
        val config = currentConfig(mangaId)
        if (!config.enabled) return rawBuffer

        if (ImageUtil.isAnimatedAndSupported(rawBuffer)) return rawBuffer

        val key = pageCacheKey(page, config)
        val existing = findCachedFile(key)
        if (existing != null) {
            return withContext(Dispatchers.IO) {
                existing.inputStream().use { Buffer().readFrom(it) }
            }
        }

        val rawBytes = rawBuffer.clone().readByteArray()
        val translatedFile = withForegroundStatus(page.index, config) {
            getOrTranslate(key, page.index, rawBytes, config, permanent = false)
        } ?: return rawBuffer
        return withContext(Dispatchers.IO) {
            translatedFile.inputStream().use { Buffer().readFrom(it) }
        }
    }

    /**
     * Used by WebGpuViewer.
     */
    suspend fun translateStreamIfEnabled(page: ReaderPage, rawStream: InputStream): InputStream {
        if (_peekRaw.value) return rawStream
        val mangaId = runCatching { page.chapter.chapter.mangaId }.getOrDefault(0L)
        val config = currentConfig(mangaId)
        if (!config.enabled) return rawStream

        val key = pageCacheKey(page, config)
        val existing = findCachedFile(key)
        if (existing != null) {
            rawStream.close()
            return existing.inputStream()
        }

        val rawBytes = withContext(Dispatchers.IO) { rawStream.use { it.readBytes() } }
        val probeBuffer = Buffer().write(rawBytes)
        if (ImageUtil.isAnimatedAndSupported(probeBuffer)) {
            return ByteArrayInputStream(rawBytes)
        }

        val translatedFile = withForegroundStatus(page.index, config) {
            getOrTranslate(key, page.index, rawBytes, config, permanent = false)
        }
        return if (translatedFile != null && translatedFile.exists()) {
            translatedFile.inputStream()
        } else {
            ByteArrayInputStream(rawBytes)
        }
    }

    /**
     * Adaptive 3-page lookahead pre-translation: cancels stale jobs if the reader skips ahead,
     * and bounds concurrent OCR/translation to 2 workers so reading stays buttery smooth.
     */
    fun preloadAhead(pages: List<ReaderPage>?, currentIndex: Int) {
        if (_peekRaw.value || pages.isNullOrEmpty()) return
        val mangaId = runCatching { pages.first().chapter.chapter.mangaId }.getOrDefault(0L)
        val config = currentConfig(mangaId)
        if (!config.enabled) return

        preloadJob?.cancel()
        preloadJob = preloadScope.launch {
            for (offset in 1..3) {
                val next = pages.getOrNull(currentIndex + offset) ?: continue
                if (next.status != Page.State.Ready) continue
                val streamFn = next.stream ?: continue
                val key = pageCacheKey(next, config)
                if (findCachedFile(key) != null || inFlight.containsKey(key)) continue

                launch {
                    preloadSemaphore.withPermit {
                        try {
                            val bytes = withContext(Dispatchers.IO) { streamFn().use { it.readBytes() } }
                            val probe = Buffer().write(bytes)
                            if (!ImageUtil.isAnimatedAndSupported(probe)) {
                                val _ = getOrTranslate(key, next.index, bytes, config, permanent = false)
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
    }

    /**
     * Loads the saved bubble OCR + translation metadata for [page] so the user can inspect
     * or edit individual speech bubbles right inside the reader.
     */
    suspend fun loadPageMetadata(page: ReaderPage): PageTranslationMetadata? = withContext(Dispatchers.IO) {
        val mangaId = runCatching { page.chapter.chapter.mangaId }.getOrDefault(0L)
        val config = currentConfig(mangaId)
        val key = pageCacheKey(page, config)
        val metaFile = findMetaFile(key) ?: return@withContext null
        runCatching {
            Json.decodeFromString<PageTranslationMetadata>(metaFile.readText())
        }.getOrNull()
    }

    /**
     * Re-renders [page] instantly (~40ms, zero OCR or API calls) using the user's edited bubble
     * texts, storing the result permanently so edits persist offline.
     */
    fun applyBubbleEdits(
        page: ReaderPage,
        editedRecords: List<SavedBubbleRecord>,
        onComplete: (Boolean) -> Unit,
    ) {
        preloadScope.launch {
            val ok = runCatching {
                val mangaId = runCatching { page.chapter.chapter.mangaId }.getOrDefault(0L)
                val config = currentConfig(mangaId)
                val key = pageCacheKey(page, config)
                val streamFn = page.stream ?: return@runCatching false
                val rawBytes = withContext(Dispatchers.IO) { streamFn().use { it.readBytes() } }
                val bitmap = decodeSafeBitmap(rawBytes) ?: return@runCatching false
                try {
                    val bubbles = editedRecords.map {
                        ReaderMergedBubble(
                            text = it.originalText,
                            left = it.left,
                            top = it.top,
                            right = it.right,
                            bottom = it.bottom,
                            isVerticalOrigin = it.isVerticalOrigin,
                        )
                    }
                    val translations = editedRecords.map { it.translatedText }
                    val redrawn = ReaderBubbleRedrawer.redrawPage(
                        context = context,
                        rawBitmap = bitmap,
                        bubbles = bubbles,
                        translations = translations,
                        config = config,
                    )
                    try {
                        withContext(Dispatchers.IO) {
                            val destFile = savedFile(key)
                            writeAtomicJpeg(redrawn, destFile)
                            writeAtomicMeta(
                                PageTranslationMetadata(
                                    pageIndex = page.index,
                                    engineLabel = "Edited",
                                    bubbles = editedRecords,
                                ),
                                savedMetaFile(key),
                            )
                            val _ = cacheFile(key).delete()
                            val _ = cacheMetaFile(key).delete()
                        }
                        true
                    } finally {
                        if (!redrawn.isRecycled) redrawn.recycle()
                    }
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            }.getOrDefault(false)

            withContext(Dispatchers.Main) { onComplete(ok) }
        }
    }

    /**
     * Invalidates only [page]'s cached files & text entries so the reader performs a fresh
     * OCR + translation pass for that single page.
     */
    fun retranslateSinglePage(page: ReaderPage, onReadyToReload: () -> Unit) {
        preloadScope.launch {
            val mangaId = runCatching { page.chapter.chapter.mangaId }.getOrDefault(0L)
            val config = currentConfig(mangaId)
            val key = pageCacheKey(page, config)

            val meta = loadPageMetadata(page)
            if (meta != null) {
                engine.invalidateTexts(meta.bubbles.map { it.originalText })
            }
            withContext(Dispatchers.IO) {
                val _ = cacheFile(key).delete()
                val _ = cacheMetaFile(key).delete()
                val _ = savedFile(key).delete()
                val _ = savedMetaFile(key).delete()
            }
            resetPeekRaw()
            withContext(Dispatchers.Main) { onReadyToReload() }
        }
    }

    /**
     * Batch-translates every page in the current chapter and stores the redrawn pages in permanent
     * offline storage (immune to the 80 MB temporary LRU eviction).
     */
    fun batchTranslateChapter(
        pages: List<ReaderPage>,
        chapterName: String,
        onComplete: () -> Unit = {},
    ) {
        if (pages.isEmpty()) return
        batchJob?.cancel()
        val mangaId = runCatching { pages.first().chapter.chapter.mangaId }.getOrDefault(0L)
        val config = currentConfig(mangaId).copy(enabled = true)
        if (!readerPreferences.autoTranslateEnabled.get()) {
            readerPreferences.autoTranslateEnabled.set(true)
        }
        resetPeekRaw()

        batchJob = preloadScope.launch {
            val total = pages.size
            _batchProgress.value = ChapterTranslateProgress(chapterName, 0, total, isRunning = true)
            var done = 0
            try {
                for (page in pages) {
                    val key = pageCacheKey(page, config)
                    val savedImg = savedFile(key)
                    if (!savedImg.exists() || savedImg.length() == 0L) {
                        val existingTemp = cacheFile(key)
                        if (existingTemp.exists() && existingTemp.length() > 0L) {
                            withContext(Dispatchers.IO) {
                                val _ = existingTemp.copyTo(savedImg, overwrite = true)
                                val tempMeta = cacheMetaFile(key)
                                if (tempMeta.exists()) {
                                    val _ = tempMeta.copyTo(savedMetaFile(key), overwrite = true)
                                }
                            }
                        } else {
                            if (page.status != Page.State.Ready) {
                                page.chapter.pageLoader?.loadPage(page)
                                val _ = withTimeoutOrNull(15_000L) {
                                    page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                                }
                            }
                            val streamFn = page.stream
                            if (page.status == Page.State.Ready && streamFn != null) {
                                val _ = runCatching {
                                    val bytes = withContext(Dispatchers.IO) { streamFn().use { it.readBytes() } }
                                    val probe = Buffer().write(bytes)
                                    if (!ImageUtil.isAnimatedAndSupported(probe)) {
                                        val _ = getOrTranslate(key, page.index, bytes, config, permanent = true)
                                    }
                                }
                            }
                        }
                    }
                    done++
                    _batchProgress.value = ChapterTranslateProgress(chapterName, done, total, isRunning = true)
                }
            } finally {
                _batchProgress.value = ChapterTranslateProgress(chapterName, done, total, isRunning = false)
                withContext(Dispatchers.Main) { onComplete() }
            }
        }
    }

    fun cancelBatchTranslate() {
        batchJob?.cancel()
        batchJob = null
        _batchProgress.value = null
    }

    fun clearCache(includePermanentSaved: Boolean = false) {
        engine.clearContextAndCache()
        preloadScope.launch(Dispatchers.IO) {
            cacheDir.listFiles()?.forEach { val _ = it.delete() }
            if (includePermanentSaved) {
                savedDir.listFiles()?.forEach { val _ = it.delete() }
            }
        }
    }

    private suspend fun <T> withForegroundStatus(
        pageIndex: Int,
        config: ReaderTranslateConfig,
        block: suspend () -> T,
    ): T {
        val label = if (config.effectiveVisionMode) {
            "Vision AI p.${pageIndex + 1}…"
        } else {
            "Translating p.${pageIndex + 1}…"
        }
        activeForegroundCount.incrementAndGet()
        _activeStatus.value = label
        return try {
            block()
        } finally {
            if (activeForegroundCount.decrementAndGet() <= 0) {
                activeForegroundCount.set(0)
                _activeStatus.value = null
            }
        }
    }

    private suspend fun getOrTranslate(
        key: String,
        pageIndex: Int,
        rawBytes: ByteArray,
        config: ReaderTranslateConfig,
        permanent: Boolean,
    ): File? {
        val targetFile = if (permanent) savedFile(key) else cacheFile(key)
        val targetMeta = if (permanent) savedMetaFile(key) else cacheMetaFile(key)
        val existing = findCachedFile(key)
        if (existing != null) {
            if (permanent && existing != targetFile) {
                withContext(Dispatchers.IO) {
                    val _ = existing.copyTo(targetFile, overwrite = true)
                    findMetaFile(key)?.let { val _ = it.copyTo(targetMeta, overwrite = true) }
                }
                return targetFile
            }
            return existing
        }

        val deferred = inFlight.computeIfAbsent(key) {
            preloadScope.async(Dispatchers.Default) {
                try {
                    performTranslateAndRedraw(pageIndex, rawBytes, config, targetFile, targetMeta, permanent)
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return deferred.await()
    }

    private suspend fun performTranslateAndRedraw(
        pageIndex: Int,
        rawBytes: ByteArray,
        config: ReaderTranslateConfig,
        destFile: File,
        destMetaFile: File,
        permanent: Boolean,
    ): File? {
        val bitmap = decodeSafeBitmap(rawBytes) ?: return null
        return try {
            val bubbles = engine.recognizeBubbles(bitmap, config)
            if (bubbles.isEmpty()) return null

            val translations = engine.translateBubbles(bitmap, bubbles, config)
            val redrawn = ReaderBubbleRedrawer.redrawPage(
                context = context,
                rawBitmap = bitmap,
                bubbles = bubbles,
                translations = translations,
                config = config,
            )

            try {
                withContext(Dispatchers.IO) {
                    writeAtomicJpeg(redrawn, destFile)
                    val records = bubbles.mapIndexed { idx, b ->
                        SavedBubbleRecord(
                            left = b.left,
                            top = b.top,
                            right = b.right,
                            bottom = b.bottom,
                            isVerticalOrigin = b.isVerticalOrigin,
                            originalText = b.text,
                            translatedText = translations.getOrElse(idx) { b.text },
                        )
                    }
                    val engineLabel = if (config.effectiveVisionMode) {
                        "${config.engine.label} Vision"
                    } else {
                        config.engine.label
                    }
                    writeAtomicMeta(PageTranslationMetadata(pageIndex, engineLabel, records), destMetaFile)
                    if (!permanent) trimDiskCacheIfNeeded()
                }
                destFile
            } finally {
                if (!redrawn.isRecycled) redrawn.recycle()
            }
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "MangaLens page translation failed; falling back to original" }
            null
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun writeAtomicJpeg(bitmap: Bitmap, destFile: File) {
        val parentDir = destFile.parentFile ?: cacheDir
        val _ = parentDir.mkdirs()
        val tmp = File(parentDir, "${destFile.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            val _ = bitmap.compress(Bitmap.CompressFormat.JPEG, 92, fos)
        }
        val _ = tmp.renameTo(destFile)
    }

    private fun writeAtomicMeta(meta: PageTranslationMetadata, destFile: File) {
        val parentDir = destFile.parentFile ?: cacheDir
        val _ = parentDir.mkdirs()
        val tmp = File(parentDir, "${destFile.name}.tmp")
        tmp.writeText(Json.encodeToString(meta))
        val _ = tmp.renameTo(destFile)
    }

    private fun decodeSafeBitmap(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val _ = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null

        var sample = 1
        while (
            (w.toLong() * h.toLong()) / (sample.toLong() * sample.toLong()) > MAX_DECODE_PIXELS ||
            w / sample > MAX_DECODE_WIDTH ||
            h / sample > MAX_DECODE_HEIGHT
        ) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun pageCacheKey(page: ReaderPage, config: ReaderTranslateConfig): String {
        val chapterId = runCatching { page.chapter.chapter.id }.getOrDefault(0L)
        val raw = "${chapterId}_${page.index}_${page.imageUrl.orEmpty()}_${config.cacheFingerprint()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun findCachedFile(key: String): File? {
        val permanent = savedFile(key)
        if (permanent.exists() && permanent.length() > 0L) return permanent
        val temp = cacheFile(key)
        if (temp.exists() && temp.length() > 0L) return temp
        return null
    }

    private fun findMetaFile(key: String): File? {
        val permanent = savedMetaFile(key)
        if (permanent.exists() && permanent.length() > 0L) return permanent
        val temp = cacheMetaFile(key)
        if (temp.exists() && temp.length() > 0L) return temp
        return null
    }

    private fun cacheFile(key: String): File = File(cacheDir, "$key.jpg")
    private fun cacheMetaFile(key: String): File = File(cacheDir, "$key.json")

    private fun savedFile(key: String): File = File(savedDir, "$key.jpg")
    private fun savedMetaFile(key: String): File = File(savedDir, "$key.json")

    private fun trimDiskCacheIfNeeded() {
        val files = cacheDir.listFiles() ?: return
        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= MAX_DISK_CACHE_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (totalBytes <= MAX_DISK_CACHE_BYTES * 0.75) break
            totalBytes -= f.length()
            val _ = f.delete()
        }
    }

    companion object {
        private const val MAX_DISK_CACHE_BYTES = 80L * 1024L * 1024L
        private const val MAX_DECODE_PIXELS = 16_000_000L
        private const val MAX_DECODE_WIDTH = 2600
        private const val MAX_DECODE_HEIGHT = 16000
    }
}
