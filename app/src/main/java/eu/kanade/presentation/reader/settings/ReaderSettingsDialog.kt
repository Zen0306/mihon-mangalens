package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import eu.kanade.presentation.components.TabbedDialog
import eu.kanade.presentation.components.TabbedDialogPaddings
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import eu.kanade.tachiyomi.ui.reader.translate.CacheStorageStats
import eu.kanade.tachiyomi.ui.reader.translate.ChapterTranslateProgress
import eu.kanade.tachiyomi.ui.reader.translate.ReaderOcrAndTranslator
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun ReaderSettingsDialog(
    onDismissRequest: () -> Unit,
    onShowMenus: () -> Unit,
    onHideMenus: () -> Unit,
    viewModel: ReaderSettingsViewModel,
    batchTranslateProgress: ChapterTranslateProgress? = null,
    cacheStats: CacheStorageStats? = null,
    hasCustomFont: Boolean = false,
    onApplyTranslateChanges: () -> Unit = {},
    onBatchTranslateChapter: () -> Unit = {},
    onExportChapterCbz: () -> Unit = {},
    onCancelBatchTranslate: () -> Unit = {},
    onEditCurrentPageBubbles: () -> Unit = {},
    onCompareCurrentPage: () -> Unit = {},
    onAutoDetectGlossary: suspend () -> Int = { 0 },
    onTestApiKey: suspend (Long) -> ReaderOcrAndTranslator.ApiKeyTestResult = {
        ReaderOcrAndTranslator.ApiKeyTestResult(false, "Unavailable", 0L)
    },
    onImportCustomFont: () -> Unit = {},
    onExportGlossaries: () -> Unit = {},
    onImportGlossaries: () -> Unit = {},
    onClearTempTranslateCache: () -> Unit = {},
    onClearAllTranslateCache: () -> Unit = {},
) {
    val tabTitles = listOf(
        stringResource(MR.strings.pref_category_reading_mode),
        stringResource(MR.strings.pref_category_general),
        stringResource(MR.strings.custom_filter),
        "Translate",
    )
    val pagerState = rememberPagerState { tabTitles.size }

    BoxWithConstraints {
        TabbedDialog(
            modifier = Modifier.heightIn(max = maxHeight * 0.78f),
            onDismissRequest = {
                onDismissRequest()
                onShowMenus()
            },
            tabTitles = tabTitles,
            pagerState = pagerState,
        ) { page ->
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window

            LaunchedEffect(pagerState.currentPage) {
                if (pagerState.currentPage == 2) {
                    window?.setDimAmount(0f)
                    onHideMenus()
                } else {
                    window?.setDimAmount(0.5f)
                    onShowMenus()
                }
            }

            Column(
                modifier = Modifier
                    .padding(vertical = TabbedDialogPaddings.Vertical)
                    .verticalScroll(rememberScrollState()),
            ) {
                when (page) {
                    0 -> ReadingModePage(viewModel)
                    1 -> GeneralPage(viewModel)
                    2 -> ColorFilterPage(viewModel)
                    3 -> TranslateSettingsPage(
                        viewModel = viewModel,
                        batchProgress = batchTranslateProgress,
                        cacheStats = cacheStats,
                        hasCustomFont = hasCustomFont,
                        onApplyAndReload = {
                            onApplyTranslateChanges()
                            onDismissRequest()
                            onShowMenus()
                        },
                        onBatchTranslateChapter = onBatchTranslateChapter,
                        onExportChapterCbz = onExportChapterCbz,
                        onCancelBatchTranslate = onCancelBatchTranslate,
                        onEditCurrentPageBubbles = {
                            onDismissRequest()
                            onShowMenus()
                            onEditCurrentPageBubbles()
                        },
                        onCompareCurrentPage = {
                            onDismissRequest()
                            onShowMenus()
                            onCompareCurrentPage()
                        },
                        onAutoDetectGlossary = onAutoDetectGlossary,
                        onTestApiKey = onTestApiKey,
                        onImportCustomFont = onImportCustomFont,
                        onExportGlossaries = onExportGlossaries,
                        onImportGlossaries = onImportGlossaries,
                        onClearTempCacheAndReload = {
                            onClearTempTranslateCache()
                            onDismissRequest()
                            onShowMenus()
                        },
                        onClearAllCacheAndReload = {
                            onClearAllTranslateCache()
                            onDismissRequest()
                            onShowMenus()
                        },
                    )
                }
            }
        }
    }
}
