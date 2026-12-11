package eu.kanade.tachiyomi.ui.reader.translate

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.EpubPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.system.notify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.Format
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ChapterTranslateProgress(
    val chapterName: String,
    val done: Int,
    val total: Int,
    val isRunning: Boolean,
)

data class CacheStorageStats(
    val tempBytes: Long,
    val savedBytes: Long,
    val tempCount: Int,
    val savedCount: Int,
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
    val isSfx: Boolean = false,
)

@Serializable
data class PageTranslationMetadata(
    val pageIndex: Int,
    val engineLabel: String,
    val bubbles: List<SavedBubbleRecord>,
)

/**
 * Native Mihon Reader page translator & redrawer injected into ReaderActivity, ReaderViewModel, and MangaViewModel.
 * - Persistent OkHttp HTTP/2 connection pool + WebP Lossy (Q88) cache on API 30+ (fallback JPEG Q92)
 * - Content-hash deduplication across mirrors + directional lookahead + thermal/battery & Wi-Fi throttling
 * - Per-manga auto-translate & source language overrides, SFX dictionary, tone presets, and Local Ollama LAN
 * - Multi-chapter background translation from Manga Details with Android progress notification
 * - Custom .ttf/.otf font import, glossary JSON backup/restore, and Translated Save/Share/Copy
 */
@Inject
@SingleIn(AppScope::class)
class ReaderPageTranslator(
    private val context: Context,
    private val readerPreferences: ReaderPreferences,
    networkHelper: NetworkHelper,
) {

    private val engine = ReaderOcrAndTranslator(networkHelper.client)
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
    private var fallbackBannerJob: Job? = null

    @Volatile
    private var lastViewedChapterId: Long = -1L

    @Volatile
    private var lastViewedIndex: Int = -1

    private val cacheDir: File by lazy {
        File(context.cacheDir, "mangalens_pages").apply { val _ = mkdirs() }
    }

    private val savedDir: File by lazy {
        File(context.filesDir, "mangalens_saved").apply { val _ = mkdirs() }
    }

    private val imageExt: String
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "webp" else "jpg"

    fun isEnabled(): Boolean = readerPreferences.autoTranslateEnabled.get() && !_peekRaw.value

    fun isEnabledForManga(mangaId: Long): Boolean {
        if (_peekRaw.value) return false
        return ReaderMangaSettingsStore.resolveEnabled(
            perMangaMode = readerPreferences.autoTranslatePerMangaMode.get(),
            globalEnabled = readerPreferences.autoTranslateEnabled.get(),
            rawJson = readerPreferences.autoTranslateMangaSettings.get(),
            mangaId = mangaId,
        )
    }

    fun setEnabledForManga(mangaId: Long, enabled: Boolean) {
        if (readerPreferences.autoTranslatePerMangaMode.get() && mangaId > 0L) {
            val raw = readerPreferences.autoTranslateMangaSettings.get()
            val updated = ReaderMangaSettingsStore.write(raw, mangaId) { it.copy(enabled = enabled) }
            readerPreferences.autoTranslateMangaSettings.set(updated)
        } else {
            readerPreferences.autoTranslateEnabled.set(enabled)
        }
    }

    fun togglePeekRaw(): Boolean {
        val next = !_peekRaw.value
        _peekRaw.value = next
        return next
    }

    fun resetPeekRaw() {
        _peekRaw.value = false
    }

    fun currentConfig(mangaId: Long = 0L): ReaderTranslateConfig {
        val perMangaMode = readerPreferences.autoTranslatePerMangaMode.get()
        val mangaSettingsJson = readerPreferences.autoTranslateMangaSettings.get()
        val enabled = ReaderMangaSettingsStore.resolveEnabled(
            perMangaMode = perMangaMode,
            globalEnabled = readerPreferences.autoTranslateEnabled.get(),
            rawJson = mangaSettingsJson,
            mangaId = mangaId,
        )
        val sourceLang = ReaderMangaSettingsStore.resolveSourceLang(
            perMangaMode = perMangaMode,
            globalSourceCode = readerPreferences.autoTranslateSourceLang.get(),
            rawJson = mangaSettingsJson,
            mangaId = mangaId,
        )
        return ReaderTranslateConfig(
            enabled = enabled,
            sourceLang = sourceLang,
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
            tonePreset = TranslateTonePreset.fromId(readerPreferences.autoTranslateTonePreset.get()),
            sfxMode = TranslateSfxMode.fromId(readerPreferences.autoTranslateSfxMode.get()),
            visionMode = readerPreferences.autoTranslateVisionMode.get(),
            hybridVision = readerPreferences.autoTranslateHybridVision.get(),
            wifiOnlyPreload = readerPreferences.autoTranslateWifiOnlyPreload.get(),
            cacheMaxMb = readerPreferences.autoTranslateCacheMaxMb.get(),
            mangaId = mangaId,
        )
    }

    suspend fun testCurrentApiKey(mangaId: Long): ReaderOcrAndTranslator.ApiKeyTestResult =
        engine.testApiKey(currentConfig(mangaId))

    /**
     * Returns the translated cached image for [page] when Auto-Translate is active and not peeking raw,
     * allowing ReaderViewModel's Save / Share / Copy actions to export the redrawn page directly.
     */
    fun findTranslatedImageFile(page: ReaderPage): File? {
        if (_peekRaw.value) return null
        val mangaId = runCatching { page.chapter.chapter.mangaId }.getOrDefault(0L)
        val config = currentConfig(mangaId)
        if (!config.enabled) return null
        val key = pageCacheKey(page, config)
        return findCachedFile(key)
    }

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
     * Directional adaptive lookahead pre-translation:
     * - Detects forward vs backward page turns so re-reading earlier pages preloads backward
     * - Respects Wi-Fi only guard and automatically scales depth from 3 -> 1 under battery saver or thermal throttling
     */
    fun preloadAhead(pages: List<ReaderPage>?, currentIndex: Int) {
        if (_peekRaw.value || pages.isNullOrEmpty()) return
        val firstChapter = runCatching { pages.first().chapter.chapter }.getOrNull()
        val mangaId = firstChapter?.mangaId ?: 0L
        val chapterId = firstChapter?.id ?: -1L
        val config = currentConfig(mangaId)
        if (!config.enabled) return

        val direction = if (chapterId == lastViewedChapterId && lastViewedIndex >= 0 &&
            currentIndex < lastViewedIndex
        ) {
            -1
        } else {
            1
        }
        lastViewedChapterId = chapterId
        lastViewedIndex = currentIndex

        if (isMeteredRestricted(config)) return
        val depth = if (isPowerOrThermalThrottled()) 1 else 3

        preloadJob?.cancel()
        preloadJob = preloadScope.launch {
            for (offset in 1..depth) {
                val next = pages.getOrNull(currentIndex + offset * direction) ?: continue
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
     * Releases ML Kit native recognizers & translators when the reader goes idle in the background,
     * freeing 40-70 MB of RAM without affecting any ongoing batch chapter job.
     */
    fun releaseIdleResources() {
        if (activeForegroundCount.get() == 0 && batchJob?.isActive != true) {
            engine.releaseIdleResources()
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
     * Re-renders [page] instantly (~20ms with dirty-rect ROI, zero OCR or API calls) using the user's edited bubble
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
                            isSfx = it.isSfx,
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
                            writeAtomicImage(redrawn, destFile)
                            writeAtomicMeta(
                                PageTranslationMetadata(
                                    pageIndex = page.index,
                                    engineLabel = "Edited",
                                    bubbles = editedRecords,
                                ),
                                savedMetaFile(key),
                            )
                            deleteAllVariants(cacheDir, key)
                            if (imageExt == "webp") {
                                val _ = File(savedDir, "$key.jpg").delete()
                            }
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
                deleteAllVariants(cacheDir, key)
                deleteAllVariants(savedDir, key)
            }
            resetPeekRaw()
            withContext(Dispatchers.Main) { onReadyToReload() }
        }
    }

    /**
     * Batch-translates every page in the current chapter (and optionally the next chapter too)
     * and stores the redrawn pages in permanent offline storage.
     */
    fun batchTranslateChapter(
        pages: List<ReaderPage>,
        chapterName: String,
        nextChapterPages: List<ReaderPage>? = null,
        onComplete: () -> Unit = {},
    ) {
        val allPages = if (!nextChapterPages.isNullOrEmpty()) pages + nextChapterPages else pages
        if (allPages.isEmpty()) return
        batchJob?.cancel()
        val mangaId = runCatching { allPages.first().chapter.chapter.mangaId }.getOrDefault(0L)
        setEnabledForManga(mangaId, true)
        val config = currentConfig(mangaId).copy(enabled = true)
        resetPeekRaw()

        batchJob = preloadScope.launch {
            val total = allPages.size
            _batchProgress.value = ChapterTranslateProgress(chapterName, 0, total, isRunning = true)
            var done = 0
            try {
                for (page in allPages) {
                    val _ = ensurePageTranslatedPermanently(page, config)
                    done++
                    _batchProgress.value = ChapterTranslateProgress(chapterName, done, total, isRunning = true)
                }
            } finally {
                _batchProgress.value = ChapterTranslateProgress(chapterName, done, total, isRunning = false)
                withContext(Dispatchers.Main) { onComplete() }
            }
        }
    }

    /**
     * Background multi-chapter batch translation invoked from the Manga Details screen.
     * Supports both downloaded chapters and Local source chapters, saving redrawn pages directly
     * into Mihon Lens's permanent offline cache with live Android notification progress.
     */
    fun batchTranslateDownloadedChapters(
        manga: Manga,
        source: Source,
        chapters: List<Chapter>,
        downloadManager: DownloadManager,
        downloadProvider: DownloadProvider,
    ) {
        if (chapters.isEmpty()) return
        batchJob?.cancel()
        setEnabledForManga(manga.id, true)
        val config = currentConfig(manga.id).copy(enabled = true)
        resetPeekRaw()

        batchJob = preloadScope.launch {
            var chaptersDone = 0
            var totalPagesTranslated = 0
            val totalChapters = chapters.size
            val title = manga.title.ifBlank { "Manga" }

            notifyBatchProgress(
                title = "Translating $title",
                text = "Preparing $totalChapters chapter(s)…",
                progress = 0,
                max = 0,
                ongoing = true,
            )

            try {
                for (chapter in chapters) {
                    val readerChapter = ReaderChapter(chapter)
                    var loader: PageLoader? = null
                    try {
                        val isDownloaded = downloadManager.isChapterDownloadedOnDisk(
                            chapter.name,
                            chapter.scanlator,
                            chapter.url,
                            manga.title,
                            source,
                        )
                        loader = when {
                            isDownloaded -> DownloadPageLoader(
                                context = context,
                                chapter = readerChapter,
                                manga = manga,
                                source = source,
                                downloadManager = downloadManager,
                                downloadProvider = downloadProvider,
                            )
                            source is LocalSource -> source.getFormat(chapter.toSChapter()).let { format ->
                                when (format) {
                                    is Format.Directory -> DirectoryPageLoader(format.file)
                                    is Format.Archive -> ArchivePageLoader(format.file.archiveReader(context))
                                    is Format.Epub -> EpubPageLoader(format.file.epubReader(context))
                                }
                            }
                            else -> null
                        }
                        if (loader == null) continue
                        readerChapter.pageLoader = loader

                        val pages = withContext(Dispatchers.IO) {
                            loader.getPages().onEach { it.chapter = readerChapter }
                        }
                        if (pages.isEmpty()) continue

                        val pageTotal = pages.size
                        var pageDone = 0
                        _batchProgress.value = ChapterTranslateProgress(
                            chapterName = "${chapter.name} (${chaptersDone + 1}/$totalChapters)",
                            done = 0,
                            total = pageTotal,
                            isRunning = true,
                        )
                        notifyBatchProgress(
                            title = "Translating $title (${chaptersDone + 1}/$totalChapters)",
                            text = "${chapter.name}: 0 / $pageTotal pages",
                            progress = 0,
                            max = pageTotal,
                            ongoing = true,
                        )

                        for (page in pages) {
                            val resultFile = ensurePageTranslatedPermanently(page, config)
                            if (resultFile != null) totalPagesTranslated++
                            pageDone++
                            _batchProgress.value = ChapterTranslateProgress(
                                chapterName = "${chapter.name} (${chaptersDone + 1}/$totalChapters)",
                                done = pageDone,
                                total = pageTotal,
                                isRunning = true,
                            )
                            if (pageDone == pageTotal || pageDone % 2 == 0) {
                                notifyBatchProgress(
                                    title = "Translating $title (${chaptersDone + 1}/$totalChapters)",
                                    text = "${chapter.name}: $pageDone / $pageTotal pages",
                                    progress = pageDone,
                                    max = pageTotal,
                                    ongoing = true,
                                )
                            }
                        }
                        chaptersDone++
                    } catch (e: Throwable) {
                        logcat(LogPriority.WARN, e) { "MangaLens chapter batch translate failed for ${chapter.name}" }
                    } finally {
                        loader?.recycle()
                    }
                }
            } finally {
                _batchProgress.value = ChapterTranslateProgress(
                    chapterName = "$title ($chaptersDone/$totalChapters chapters)",
                    done = totalPagesTranslated,
                    total = totalPagesTranslated,
                    isRunning = false,
                )
                notifyBatchProgress(
                    title = "Translated $title",
                    text = "$chaptersDone chapter(s) · $totalPagesTranslated pages saved offline",
                    progress = 0,
                    max = 0,
                    ongoing = false,
                )
            }
        }
    }

    private fun notifyBatchProgress(
        title: String,
        text: String,
        progress: Int,
        max: Int,
        ongoing: Boolean,
    ) {
        context.notify(NOTIFICATION_ID_BATCH_TRANSLATE, Notifications.CHANNEL_COMMON) {
            setContentTitle(title)
            setContentText(text)
            setSmallIcon(
                if (ongoing) {
                    android.R.drawable.stat_sys_download
                } else {
                    android.R.drawable.stat_sys_download_done
                },
            )
            setOnlyAlertOnce(true)
            setOngoing(ongoing)
            setAutoCancel(!ongoing)
            if (ongoing) {
                setProgress(max, progress, max <= 0)
            } else {
                setProgress(0, 0, false)
            }
        }
    }

    /**
     * Translates any remaining pages of the chapter and exports a clean .cbz archive directly to
     * Android's Downloads/MihonLens/<MangaTitle>/<ChapterName>.cbz (readable in any comic app or Local source).
     */
    fun exportTranslatedChapterCbz(
        pages: List<ReaderPage>,
        mangaTitle: String,
        chapterName: String,
        onComplete: (String?) -> Unit,
    ) {
        if (pages.isEmpty()) {
            onComplete(null)
            return
        }
        batchJob?.cancel()
        val mangaId = runCatching { pages.first().chapter.chapter.mangaId }.getOrDefault(0L)
        val config = currentConfig(mangaId).copy(enabled = true)

        batchJob = preloadScope.launch {
            val total = pages.size
            _batchProgress.value = ChapterTranslateProgress("Export CBZ · $chapterName", 0, total, isRunning = true)
            var done = 0
            var savedLabel: String? = null
            try {
                val pageFiles = ArrayList<Pair<String, ByteArray>>(total)
                for (page in pages) {
                    val translatedFile = ensurePageTranslatedPermanently(page, config)
                    val (ext, bytes) = if (translatedFile != null && translatedFile.exists()) {
                        val fileExt = translatedFile.extension.ifBlank { "jpg" }
                        fileExt to withContext(Dispatchers.IO) { translatedFile.readBytes() }
                    } else {
                        val streamFn = page.stream
                        val raw = if (page.status == Page.State.Ready && streamFn != null) {
                            withContext(Dispatchers.IO) {
                                runCatching { streamFn().use { it.readBytes() } }.getOrNull()
                            }
                        } else {
                            null
                        }
                        "jpg" to raw
                    }
                    if (bytes != null && bytes.isNotEmpty()) {
                        val name = "%03d.%s".format(page.index + 1, ext)
                        pageFiles.add(name to bytes)
                    }
                    done++
                    _batchProgress.value =
                        ChapterTranslateProgress("Export CBZ · $chapterName", done, total, isRunning = true)
                }

                if (pageFiles.isNotEmpty()) {
                    savedLabel = withContext(Dispatchers.IO) {
                        writeCbzToDownloads(mangaTitle, chapterName, pageFiles)
                    }
                }
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e) { "MangaLens CBZ export failed" }
            } finally {
                _batchProgress.value =
                    ChapterTranslateProgress("Export CBZ · $chapterName", done, total, isRunning = false)
                withContext(Dispatchers.Main) { onComplete(savedLabel) }
            }
        }
    }

    /**
     * Imports a user-supplied .ttf or .otf comic font into app-private storage, validating it via Android's
     * Typeface loader before activating [TranslateFontStyle.CUSTOM].
     */
    suspend fun importCustomFont(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val dest = ReaderBubbleRedrawer.customFontFile(context)
            val tmp = File(dest.parentFile ?: context.filesDir, "custom_comic_validate.tmp")
            val input = context.contentResolver.openInputStream(uri) ?: return@runCatching false
            var totalBytes = 0L
            input.use { src ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        totalBytes += n
                        if (totalBytes > MAX_CUSTOM_FONT_BYTES) {
                            val _ = tmp.delete()
                            return@runCatching false
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
            if (totalBytes < 1024L) {
                val _ = tmp.delete()
                return@runCatching false
            }
            val parsed = runCatching { Typeface.createFromFile(tmp) }.getOrNull()
            if (parsed == null) {
                val _ = tmp.delete()
                return@runCatching false
            }
            val renamed = tmp.renameTo(dest)
            if (renamed) {
                readerPreferences.autoTranslateFontStyle.set(TranslateFontStyle.CUSTOM.id)
            }
            renamed
        }.getOrDefault(false)
    }

    /**
     * Exports global + all per-series glossaries to Downloads/MihonLens/mangalens_glossaries.json.
     */
    suspend fun exportGlossariesToDownloads(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val jsonText = ReaderGlossaryProcessor.exportBackupJson(
                globalGlossary = readerPreferences.autoTranslateGlossary.get(),
                mangaGlossariesJson = readerPreferences.autoTranslateMangaGlossaries.get(),
            )
            val bytes = jsonText.toByteArray(Charsets.UTF_8)
            val fileName = "mangalens_glossaries.json"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/MihonLens"
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return@runCatching null
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                val _ = resolver.update(uri, values, null, null)
                "Downloads/MihonLens/$fileName"
            } else {
                val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                val targetDir = File(baseDir, "MihonLens").apply { val _ = mkdirs() }
                val outFile = File(targetDir, fileName)
                outFile.writeBytes(bytes)
                outFile.absolutePath
            }
        }.getOrNull()
    }

    /**
     * Imports a previously exported glossary JSON backup, merging non-empty entries without wiping existing ones.
     * Returns total series glossaries imported (plus 1 if global glossary updated), or -1 if invalid.
     */
    suspend fun importGlossariesFromUri(uri: Uri): Int = withContext(Dispatchers.IO) {
        runCatching {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: return@runCatching -1
            val bundle = ReaderGlossaryProcessor.importBackupJson(raw) ?: return@runCatching -1
            var mergedCount = 0

            if (bundle.globalGlossary.isNotBlank()) {
                val existingGlobal = readerPreferences.autoTranslateGlossary.get().trim()
                val nextGlobal = if (existingGlobal.isEmpty()) {
                    bundle.globalGlossary.trim()
                } else {
                    "$existingGlobal\n${bundle.globalGlossary.trim()}"
                }
                readerPreferences.autoTranslateGlossary.set(nextGlobal)
                mergedCount++
            }

            var currentMangaJson = readerPreferences.autoTranslateMangaGlossaries.get()
            for ((mangaIdStr, glossaryText) in bundle.mangaGlossaries) {
                val mId = mangaIdStr.toLongOrNull() ?: continue
                if (glossaryText.isBlank()) continue
                val existing = ReaderGlossaryProcessor.readMangaGlossary(currentMangaJson, mId).trim()
                val merged = if (existing.isEmpty()) {
                    glossaryText.trim()
                } else {
                    "$existing\n${glossaryText.trim()}"
                }
                currentMangaJson = ReaderGlossaryProcessor.writeMangaGlossary(currentMangaJson, mId, merged)
                mergedCount++
            }
            readerPreferences.autoTranslateMangaGlossaries.set(currentMangaJson)
            mergedCount
        }.getOrDefault(-1)
    }

    fun getCacheStats(): CacheStorageStats {
        val tempFiles = cacheDir.listFiles().orEmpty()
        val savedFiles = savedDir.listFiles().orEmpty()
        val tempBytes = tempFiles.sumOf { it.length() }
        val savedBytes = savedFiles.sumOf { it.length() }
        val tempCount = tempFiles.count { it.extension == "webp" || it.extension == "jpg" }
        val savedCount = savedFiles.count { it.extension == "webp" || it.extension == "jpg" }
        return CacheStorageStats(
            tempBytes = tempBytes,
            savedBytes = savedBytes,
            tempCount = tempCount,
            savedCount = savedCount,
        )
    }

    private suspend fun ensurePageTranslatedPermanently(
        page: ReaderPage,
        config: ReaderTranslateConfig,
    ): File? {
        val key = pageCacheKey(page, config)
        val existingSaved = findExistingImageInDir(savedDir, key)
        if (existingSaved != null) return existingSaved

        val existingTemp = findExistingImageInDir(cacheDir, key)
        if (existingTemp != null) {
            val destImg = File(savedDir, "$key.${existingTemp.extension}")
            withContext(Dispatchers.IO) {
                val _ = existingTemp.copyTo(destImg, overwrite = true)
                val tempMeta = cacheMetaFile(key)
                if (tempMeta.exists()) {
                    val _ = tempMeta.copyTo(savedMetaFile(key), overwrite = true)
                }
            }
            return destImg
        }

        if (page.status != Page.State.Ready) {
            page.chapter.pageLoader?.loadPage(page)
            val _ = withTimeoutOrNull(15_000L) {
                page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
            }
        }
        val streamFn = page.stream ?: return null
        if (page.status != Page.State.Ready) return null

        return runCatching {
            val bytes = withContext(Dispatchers.IO) { streamFn().use { it.readBytes() } }
            val probe = Buffer().write(bytes)
            if (ImageUtil.isAnimatedAndSupported(probe)) return@runCatching null
            getOrTranslate(key, page.index, bytes, config, permanent = true)
        }.getOrNull()
    }

    private fun writeCbzToDownloads(
        mangaTitle: String,
        chapterName: String,
        pages: List<Pair<String, ByteArray>>,
    ): String? {
        val safeManga = sanitizeFilename(mangaTitle.ifBlank { "Manga" })
        val safeChapter = sanitizeFilename(chapterName.ifBlank { "Chapter" })
        val fileName = "$safeChapter [Translated].cbz"

        fun writeZip(out: OutputStream) {
            ZipOutputStream(out).use { zos ->
                for ((entryName, bytes) in pages) {
                    zos.putNextEntry(ZipEntry(entryName))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPath = "${Environment.DIRECTORY_DOWNLOADS}/MihonLens/$safeManga"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.comicbook+zip")
                put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { writeZip(it) } ?: return null
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            val _ = resolver.update(uri, values, null, null)
            "Downloads/MihonLens/$safeManga/$fileName"
        } else {
            val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val targetDir = File(baseDir, "MihonLens/$safeManga").apply { val _ = mkdirs() }
            val outFile = File(targetDir, fileName)
            FileOutputStream(outFile).use { writeZip(it) }
            outFile.absolutePath
        }
    }

    private fun sanitizeFilename(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(60).ifEmpty { "Chapter" }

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
        val label = if (config.effectiveVisionMode && !isMeteredRestricted(config)) {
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
                if (fallbackBannerJob?.isActive != true) {
                    _activeStatus.value = null
                }
            }
        }
    }

    private fun showFallbackNotice(engineLabel: String) {
        if (!engineLabel.contains('→')) return
        fallbackBannerJob?.cancel()
        fallbackBannerJob = preloadScope.launch {
            _activeStatus.value = engineLabel
            delay(3_200L)
            if (activeForegroundCount.get() == 0 && _activeStatus.value == engineLabel) {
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
            if (permanent && existing.parentFile != savedDir) {
                val destSaved = File(savedDir, "$key.${existing.extension}")
                withContext(Dispatchers.IO) {
                    val _ = existing.copyTo(destSaved, overwrite = true)
                    findMetaFile(key)?.let { val _ = it.copyTo(targetMeta, overwrite = true) }
                }
                return destSaved
            }
            return existing
        }

        // Content-hash deduplication: if the exact same scan was already translated on another mirror/chapter,
        // reuse its redrawn output in ~2 ms with zero OCR or API calls.
        val contentHash = computeContentHash(rawBytes, config)
        val reused = tryReuseByContentHash(contentHash, targetFile, targetMeta)
        if (reused != null) return reused

        val deferred = inFlight.computeIfAbsent(key) {
            preloadScope.async(Dispatchers.Default) {
                try {
                    val result = performTranslateAndRedraw(
                        pageIndex = pageIndex,
                        rawBytes = rawBytes,
                        config = config,
                        destFile = targetFile,
                        destMetaFile = targetMeta,
                        permanent = permanent,
                    )
                    if (result != null) {
                        withContext(Dispatchers.IO) {
                            recordContentHashRef(contentHash, result, targetMeta)
                        }
                    }
                    result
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
            val bubbles = engine.recognizeBubbles(
                bitmap = bitmap,
                config = config,
                maxSmallBoosts = computeAdaptiveBoostBudget(),
            )
            if (bubbles.isEmpty()) return null

            val batchResult = engine.translateBubbles(
                bitmap = bitmap,
                bubbles = bubbles,
                config = config,
                allowVisionUpload = !isMeteredRestricted(config),
            )
            val translations = batchResult.translations
            showFallbackNotice(batchResult.engineLabel)

            val redrawn = ReaderBubbleRedrawer.redrawPage(
                context = context,
                rawBitmap = bitmap,
                bubbles = bubbles,
                translations = translations,
                config = config,
            )

            try {
                withContext(Dispatchers.IO) {
                    writeAtomicImage(redrawn, destFile)
                    val records = bubbles.mapIndexed { idx, b ->
                        SavedBubbleRecord(
                            left = b.left,
                            top = b.top,
                            right = b.right,
                            bottom = b.bottom,
                            isVerticalOrigin = b.isVerticalOrigin,
                            originalText = b.text,
                            translatedText = translations.getOrElse(idx) { b.text },
                            isSfx = b.isSfx,
                        )
                    }
                    writeAtomicMeta(PageTranslationMetadata(pageIndex, batchResult.engineLabel, records), destMetaFile)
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

    private fun isPowerOrThermalThrottled(): Boolean {
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching false
            if (pm.isPowerSaveMode) return@runCatching true
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        }.getOrDefault(false)
    }

    private fun computeAdaptiveBoostBudget(): Int = if (isPowerOrThermalThrottled()) 4 else 12

    private fun isMeteredRestricted(config: ReaderTranslateConfig): Boolean {
        if (!config.wifiOnlyPreload) return false
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching false
            cm.isActiveNetworkMetered
        }.getOrDefault(false)
    }

    private fun writeAtomicImage(bitmap: Bitmap, destFile: File) {
        val parentDir = destFile.parentFile ?: cacheDir
        val _ = parentDir.mkdirs()
        val tmp = File(parentDir, "${destFile.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && destFile.extension == "webp") {
                bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 88, fos)
            } else {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, fos)
            }
            if (!ok) {
                val _ = bitmap.compress(Bitmap.CompressFormat.JPEG, 92, fos)
            }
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

    /**
     * Fast sampled content fingerprint (head 4KB + middle 4KB + tail 4KB + byte length + config fingerprint)
     * so identical scans served from another mirror hit the cache in ~2 ms.
     */
    private fun computeContentHash(rawBytes: ByteArray, config: ReaderTranslateConfig): String {
        val md = MessageDigest.getInstance("SHA-256")
        val n = rawBytes.size
        md.update(n.toString().toByteArray())
        md.update(config.cacheFingerprint().toByteArray())
        if (n <= 12_288) {
            md.update(rawBytes)
        } else {
            md.update(rawBytes, 0, 4096)
            md.update(rawBytes, (n / 2) - 2048, 4096)
            md.update(rawBytes, n - 4096, 4096)
        }
        return md.digest().take(12).joinToString("") { "%02x".format(it) }
    }

    private suspend fun tryReuseByContentHash(
        contentHash: String,
        targetFile: File,
        targetMeta: File,
    ): File? = withContext(Dispatchers.IO) {
        val refFile = File(cacheDir, "ref_$contentHash.txt")
        if (!refFile.exists()) return@withContext null
        val lines = runCatching { refFile.readLines() }.getOrNull() ?: return@withContext null
        val imgPath = lines.getOrNull(0)?.trim().orEmpty()
        val metaPath = lines.getOrNull(1)?.trim().orEmpty()
        if (imgPath.isEmpty()) return@withContext null
        val srcImg = File(imgPath)
        if (!srcImg.exists() || srcImg.length() <= 0L) {
            val _ = refFile.delete()
            return@withContext null
        }
        runCatching {
            val dest = File(targetFile.parentFile ?: cacheDir, "${targetFile.nameWithoutExtension}.${srcImg.extension}")
            if (srcImg.absolutePath != dest.absolutePath) {
                val _ = srcImg.copyTo(dest, overwrite = true)
            }
            val srcMeta = File(metaPath)
            if (srcMeta.exists() && srcMeta.absolutePath != targetMeta.absolutePath) {
                val _ = srcMeta.copyTo(targetMeta, overwrite = true)
            }
            dest
        }.getOrNull()
    }

    private fun recordContentHashRef(contentHash: String, imageFile: File, metaFile: File) {
        val _ = runCatching {
            val refFile = File(cacheDir, "ref_$contentHash.txt")
            refFile.writeText("${imageFile.absolutePath}\n${metaFile.absolutePath}")
        }
    }

    private fun findExistingImageInDir(dir: File, key: String): File? {
        val webp = File(dir, "$key.webp")
        if (webp.exists() && webp.length() > 0L) return webp
        val jpg = File(dir, "$key.jpg")
        if (jpg.exists() && jpg.length() > 0L) return jpg
        return null
    }

    private fun deleteAllVariants(dir: File, key: String) {
        val _ = File(dir, "$key.webp").delete()
        val _ = File(dir, "$key.jpg").delete()
        val _ = File(dir, "$key.json").delete()
    }

    private fun findCachedFile(key: String): File? {
        findExistingImageInDir(savedDir, key)?.let { return it }
        findExistingImageInDir(cacheDir, key)?.let { return it }
        return null
    }

    private fun findMetaFile(key: String): File? {
        val permanent = savedMetaFile(key)
        if (permanent.exists() && permanent.length() > 0L) return permanent
        val temp = cacheMetaFile(key)
        if (temp.exists() && temp.length() > 0L) return temp
        return null
    }

    private fun cacheFile(key: String): File = File(cacheDir, "$key.$imageExt")
    private fun cacheMetaFile(key: String): File = File(cacheDir, "$key.json")

    private fun savedFile(key: String): File = File(savedDir, "$key.$imageExt")
    private fun savedMetaFile(key: String): File = File(savedDir, "$key.json")

    private fun trimDiskCacheIfNeeded() {
        val maxBytes = readerPreferences.autoTranslateCacheMaxMb.get().coerceIn(50, 1000) * 1024L * 1024L
        val files = cacheDir.listFiles() ?: return
        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= maxBytes) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (totalBytes <= maxBytes * 0.75) break
            totalBytes -= f.length()
            val _ = f.delete()
        }
    }

    companion object {
        private const val NOTIFICATION_ID_BATCH_TRANSLATE = 42091
        private const val MAX_CUSTOM_FONT_BYTES = 15L * 1024L * 1024L
        private const val MAX_DECODE_PIXELS = 16_000_000L
        private const val MAX_DECODE_WIDTH = 2600
        private const val MAX_DECODE_HEIGHT = 16000
    }
}
