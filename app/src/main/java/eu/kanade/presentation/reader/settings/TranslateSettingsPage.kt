package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.TabbedDialogPaddings
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import eu.kanade.tachiyomi.ui.reader.translate.ChapterTranslateProgress
import eu.kanade.tachiyomi.ui.reader.translate.ReaderGlossaryProcessor
import eu.kanade.tachiyomi.ui.reader.translate.ReaderMangaSettingsStore
import eu.kanade.tachiyomi.ui.reader.translate.ReaderOcrAndTranslator
import eu.kanade.tachiyomi.ui.reader.translate.TranslateEngine
import eu.kanade.tachiyomi.ui.reader.translate.TranslateFontStyle
import eu.kanade.tachiyomi.ui.reader.translate.TranslateHonorificMode
import eu.kanade.tachiyomi.ui.reader.translate.TranslateSourceLang
import eu.kanade.tachiyomi.ui.reader.translate.TranslateTargetLang
import kotlinx.coroutines.launch
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.util.collectAsState

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.TranslateSettingsPage(
    viewModel: ReaderSettingsViewModel,
    batchProgress: ChapterTranslateProgress?,
    onApplyAndReload: () -> Unit,
    onBatchTranslateChapter: () -> Unit,
    onExportChapterCbz: () -> Unit,
    onCancelBatchTranslate: () -> Unit,
    onEditCurrentPageBubbles: () -> Unit,
    onTestApiKey: suspend (Long) -> ReaderOcrAndTranslator.ApiKeyTestResult,
    onClearCacheAndReload: () -> Unit,
) {
    val prefs = viewModel.preferences
    val manga by viewModel.mangaFlow.collectAsState()
    val mangaId = manga?.id ?: 0L
    val mangaTitle = manga?.title
    val scope = rememberCoroutineScope()

    val globalEnabled by prefs.autoTranslateEnabled.collectAsState()
    val perMangaMode by prefs.autoTranslatePerMangaMode.collectAsState()
    val mangaSettingsJson by prefs.autoTranslateMangaSettings.collectAsState()
    val globalSourceCode by prefs.autoTranslateSourceLang.collectAsState()
    val targetCode by prefs.autoTranslateTargetLang.collectAsState()
    val engineId by prefs.autoTranslateEngine.collectAsState()
    val fontId by prefs.autoTranslateFontStyle.collectAsState()
    val fontScale by prefs.autoTranslateFontScale.collectAsState()
    val honorificId by prefs.autoTranslateHonorifics.collectAsState()
    val apiModel by prefs.autoTranslateApiModel.collectAsState()
    val apiBaseUrl by prefs.autoTranslateApiBaseUrl.collectAsState()
    val globalGlossary by prefs.autoTranslateGlossary.collectAsState()
    val allMangaGlossaries by prefs.autoTranslateMangaGlossaries.collectAsState()

    val effectiveEnabled = remember(perMangaMode, globalEnabled, mangaSettingsJson, mangaId) {
        ReaderMangaSettingsStore.resolveEnabled(perMangaMode, globalEnabled, mangaSettingsJson, mangaId)
    }
    val effectiveSource = remember(perMangaMode, globalSourceCode, mangaSettingsJson, mangaId) {
        ReaderMangaSettingsStore.resolveSourceLang(perMangaMode, globalSourceCode, mangaSettingsJson, mangaId)
    }

    val activeEngine = TranslateEngine.fromId(engineId)
    val seriesGlossary = remember(allMangaGlossaries, mangaId) {
        ReaderGlossaryProcessor.readMangaGlossary(allMangaGlossaries, mangaId)
    }

    var testingKey by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ReaderOcrAndTranslator.ApiKeyTestResult?>(null) }

    CheckboxItem(
        label = if (perMangaMode && !mangaTitle.isNullOrBlank()) {
            "Auto-translate this series (${mangaTitle.take(20)})"
        } else {
            "Auto-translate & redraw pages"
        },
        checked = effectiveEnabled,
        onClick = {
            val next = !effectiveEnabled
            if (perMangaMode && mangaId > 0L) {
                val updated = ReaderMangaSettingsStore.write(mangaSettingsJson, mangaId) {
                    it.copy(enabled = next)
                }
                prefs.autoTranslateMangaSettings.set(updated)
            } else {
                prefs.autoTranslateEnabled.set(next)
            }
        },
    )

    CheckboxItem(
        label = "Remember ON/OFF & source language per manga",
        pref = prefs.autoTranslatePerMangaMode,
    )

    ChipSectionHeader(
        if (perMangaMode && mangaId > 0L) "Source language (this series)" else "Source language",
    )
    ChipFlow {
        TranslateSourceLang.entries.forEach { lang ->
            FilterChip(
                selected = effectiveSource.code == lang.code,
                onClick = {
                    if (perMangaMode && mangaId > 0L) {
                        val updated = ReaderMangaSettingsStore.write(mangaSettingsJson, mangaId) {
                            it.copy(sourceLangCode = lang.code)
                        }
                        prefs.autoTranslateMangaSettings.set(updated)
                    } else {
                        prefs.autoTranslateSourceLang.set(lang.code)
                    }
                },
                label = { Text(lang.label) },
            )
        }
    }

    ChipSectionHeader("Translate into")
    ChipFlow {
        TranslateTargetLang.entries.forEach { lang ->
            FilterChip(
                selected = targetCode == lang.code,
                onClick = { prefs.autoTranslateTargetLang.set(lang.code) },
                label = { Text(lang.shortBadge) },
            )
        }
    }

    ChipSectionHeader("Translation engine")
    ChipFlow {
        TranslateEngine.entries.forEach { engine ->
            FilterChip(
                selected = engineId == engine.id,
                onClick = {
                    prefs.autoTranslateEngine.set(engine.id)
                    testResult = null
                },
                label = { Text(engine.label) },
            )
        }
    }

    if (activeEngine.requiresUserApiKey) {
        Text(
            text = "Provide your own ${activeEngine.label} API key (stored only on your device). " +
                "Falls back to Free Online if blank.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        )
        val apiKeyState = rememberTextFieldState(initialText = prefs.autoTranslateApiKey.get())
        var hideApiKey by remember { mutableStateOf(true) }
        LaunchedEffect(apiKeyState.text) {
            prefs.autoTranslateApiKey.set(apiKeyState.text.toString().trim())
        }
        OutlinedSecureTextField(
            state = apiKeyState,
            label = { Text("Your ${activeEngine.label} API key") },
            trailingIcon = {
                IconButton(onClick = { hideApiKey = !hideApiKey }) {
                    Icon(
                        imageVector = if (hideApiKey) {
                            MaterialSymbols.RoundedFilled.Visibility
                        } else {
                            MaterialSymbols.RoundedFilled.VisibilityOff
                        },
                        contentDescription = null,
                    )
                }
            },
            textObfuscationMode = if (hideApiKey) {
                TextObfuscationMode.Hidden
            } else {
                TextObfuscationMode.Visible
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        )
        if (activeEngine.supportsVision) {
            CheckboxItem(
                label = "Vision AI mode (read image & fix kanji OCR using your key)",
                pref = prefs.autoTranslateVisionMode,
            )
        }
        if (activeEngine == TranslateEngine.GEMINI || activeEngine == TranslateEngine.OPENAI) {
            OutlinedTextField(
                value = apiModel,
                onValueChange = { prefs.autoTranslateApiModel.set(it.trim()) },
                label = { Text("Model (optional)") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
            )
        }
        if (activeEngine == TranslateEngine.OPENAI || activeEngine == TranslateEngine.DEEPL) {
            OutlinedTextField(
                value = apiBaseUrl,
                onValueChange = { prefs.autoTranslateApiBaseUrl.set(it.trim()) },
                label = { Text("Custom base URL (optional)") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
            )
        }
        OutlinedButton(
            enabled = !testingKey,
            onClick = {
                testingKey = true
                testResult = null
                scope.launch {
                    testResult = onTestApiKey(mangaId)
                    testingKey = false
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        ) {
            Text(if (testingKey) "Testing ${activeEngine.label} key…" else "Test API key")
        }
        val probe = testResult
        if (probe != null) {
            Text(
                text = probe.message,
                style = MaterialTheme.typography.bodySmall,
                color = if (probe.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 2.dp),
            )
        }
    }

    ChipSectionHeader("Honorifics & style")
    ChipFlow {
        TranslateHonorificMode.entries.forEach { mode ->
            FilterChip(
                selected = honorificId == mode.id,
                onClick = { prefs.autoTranslateHonorifics.set(mode.id) },
                label = { Text(mode.label) },
            )
        }
    }

    ChipSectionHeader("Character & term glossary (works on all engines)")
    if (mangaId > 0L) {
        val seriesLabel = if (!mangaTitle.isNullOrBlank()) {
            "Series glossary (${mangaTitle.take(24)})"
        } else {
            "Series glossary (this manga)"
        }
        OutlinedTextField(
            value = seriesGlossary,
            onValueChange = { updated ->
                val nextJson = ReaderGlossaryProcessor.writeMangaGlossary(allMangaGlossaries, mangaId, updated)
                prefs.autoTranslateMangaGlossaries.set(nextJson)
            },
            label = { Text(seriesLabel) },
            placeholder = { Text("五条悟=Gojo, 領域展開=Domain Expansion") },
            maxLines = 3,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        )
    }
    OutlinedTextField(
        value = globalGlossary,
        onValueChange = { prefs.autoTranslateGlossary.set(it) },
        label = { Text("Global glossary (all manga)") },
        placeholder = { Text("先輩=Senpai, ルフィ=Luffy") },
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
    )

    ChipSectionHeader("Comic lettering font")
    ChipFlow {
        TranslateFontStyle.entries.forEach { style ->
            FilterChip(
                selected = fontId == style.id,
                onClick = { prefs.autoTranslateFontStyle.set(style.id) },
                label = { Text(style.label) },
            )
        }
    }

    CheckboxItem(label = "Strip Japanese furigana", pref = prefs.autoTranslateFilterFurigana)
    CheckboxItem(label = "Skip stylized SFX", pref = prefs.autoTranslateFilterSfx)
    CheckboxItem(label = "2× small-text, dark-bubble & screentone OCR boost", pref = prefs.autoTranslateSmallTextBoost)
    CheckboxItem(label = "ALL-CAPS manga lettering", pref = prefs.autoTranslateAllCaps)

    SliderItem(
        value = fontScale,
        valueRange = 80..140,
        steps = 11,
        label = "Text size scale",
        valueString = "$fontScale%",
        onChange = { prefs.autoTranslateFontScale.set(it) },
        pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    )

    if (effectiveEnabled) {
        OutlinedButton(
            onClick = onEditCurrentPageBubbles,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        ) {
            Text("Inspect / edit current page bubbles")
        }
    }

    if (batchProgress != null && batchProgress.isRunning) {
        val ratio = if (batchProgress.total > 0) {
            batchProgress.done.toFloat() / batchProgress.total.toFloat()
        } else {
            0f
        }
        Text(
            text = "${batchProgress.chapterName}: ${batchProgress.done} / ${batchProgress.total} pages…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        )
        LinearProgressIndicator(
            progress = { ratio },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 2.dp),
        )
        OutlinedButton(
            onClick = onCancelBatchTranslate,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        ) {
            Text("Cancel chapter job")
        }
    } else {
        FilledTonalButton(
            onClick = onBatchTranslateChapter,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        ) {
            Text("Pre-translate & save chapter offline")
        }
        OutlinedButton(
            onClick = onExportChapterCbz,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 2.dp),
        ) {
            Text("Export translated chapter (.cbz to Downloads)")
        }
    }

    Button(
        onClick = onApplyAndReload,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
    ) {
        Text("Apply & refresh chapter")
    }

    OutlinedButton(
        onClick = onClearCacheAndReload,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 2.dp),
    ) {
        Text("Clear translation cache & re-translate")
    }
}

@Composable
private fun ChipSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            start = TabbedDialogPaddings.Horizontal,
            end = TabbedDialogPaddings.Horizontal,
            top = 10.dp,
            bottom = 4.dp,
        ),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipFlow(content: @Composable () -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TabbedDialogPaddings.Horizontal),
    ) {
        content()
    }
}
