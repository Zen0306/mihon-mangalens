package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.SuggestionChip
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
import eu.kanade.tachiyomi.ui.reader.translate.CacheStorageStats
import eu.kanade.tachiyomi.ui.reader.translate.ChapterTranslateProgress
import eu.kanade.tachiyomi.ui.reader.translate.ReaderGlossaryProcessor
import eu.kanade.tachiyomi.ui.reader.translate.ReaderMangaSettingsStore
import eu.kanade.tachiyomi.ui.reader.translate.ReaderOcrAndTranslator
import eu.kanade.tachiyomi.ui.reader.translate.TranslateEngine
import eu.kanade.tachiyomi.ui.reader.translate.TranslateFontStyle
import eu.kanade.tachiyomi.ui.reader.translate.TranslateHonorificMode
import eu.kanade.tachiyomi.ui.reader.translate.TranslateSfxMode
import eu.kanade.tachiyomi.ui.reader.translate.TranslateSourceLang
import eu.kanade.tachiyomi.ui.reader.translate.TranslateTargetLang
import eu.kanade.tachiyomi.ui.reader.translate.TranslateTonePreset
import kotlinx.coroutines.launch
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.util.collectAsState
import java.util.Locale

private data class ProviderPreset(
    val label: String,
    val baseUrl: String,
    val model: String,
)

private val OPENAI_PRESETS = listOf(
    ProviderPreset("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
    ProviderPreset("OpenRouter", "https://openrouter.ai/api/v1", "google/gemini-2.0-flash-001"),
    ProviderPreset("Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"),
    ProviderPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
)

private val LOCAL_LLM_PRESETS = listOf(
    ProviderPreset("Ollama LAN", "http://192.168.1.100:11434/v1", "qwen2.5:7b"),
    ProviderPreset("LM Studio LAN", "http://192.168.1.100:1234/v1", "local-model"),
    ProviderPreset("Sugoi / Kotoba LAN", "http://192.168.1.100:14366/v1", "sugoi-v4"),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.TranslateSettingsPage(
    viewModel: ReaderSettingsViewModel,
    batchProgress: ChapterTranslateProgress?,
    cacheStats: CacheStorageStats?,
    hasCustomFont: Boolean,
    onApplyAndReload: () -> Unit,
    onBatchTranslateChapter: () -> Unit,
    onExportChapterCbz: () -> Unit,
    onCancelBatchTranslate: () -> Unit,
    onEditCurrentPageBubbles: () -> Unit,
    onCompareCurrentPage: () -> Unit,
    onAutoDetectGlossary: suspend () -> Int,
    onTestApiKey: suspend (Long) -> ReaderOcrAndTranslator.ApiKeyTestResult,
    onImportCustomFont: () -> Unit,
    onExportGlossaries: () -> Unit,
    onImportGlossaries: () -> Unit,
    onClearTempCacheAndReload: () -> Unit,
    onClearAllCacheAndReload: () -> Unit,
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
    val globalFontId by prefs.autoTranslateFontStyle.collectAsState()
    val fontScale by prefs.autoTranslateFontScale.collectAsState()
    val honorificId by prefs.autoTranslateHonorifics.collectAsState()
    val globalToneId by prefs.autoTranslateTonePreset.collectAsState()
    val globalSfxModeId by prefs.autoTranslateSfxMode.collectAsState()
    val globalAllCaps by prefs.autoTranslateAllCaps.collectAsState()
    val visionMode by prefs.autoTranslateVisionMode.collectAsState()
    val cacheMaxMb by prefs.autoTranslateCacheMaxMb.collectAsState()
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
    val effectiveTone = remember(perMangaMode, globalToneId, mangaSettingsJson, mangaId) {
        ReaderMangaSettingsStore.resolveTonePreset(perMangaMode, globalToneId, mangaSettingsJson, mangaId)
    }
    val effectiveSfxMode = remember(perMangaMode, globalSfxModeId, mangaSettingsJson, mangaId) {
        ReaderMangaSettingsStore.resolveSfxMode(perMangaMode, globalSfxModeId, mangaSettingsJson, mangaId)
    }
    val effectiveFont = remember(perMangaMode, globalFontId, mangaSettingsJson, mangaId) {
        ReaderMangaSettingsStore.resolveFontStyle(perMangaMode, globalFontId, mangaSettingsJson, mangaId)
    }
    val effectiveAllCaps = remember(perMangaMode, globalAllCaps, mangaSettingsJson, mangaId) {
        ReaderMangaSettingsStore.resolveAllCaps(perMangaMode, globalAllCaps, mangaSettingsJson, mangaId)
    }

    val activeEngine = TranslateEngine.fromId(engineId)
    val isLlmEngine = activeEngine == TranslateEngine.GEMINI ||
        activeEngine == TranslateEngine.OPENAI ||
        activeEngine == TranslateEngine.LOCAL_OLLAMA
    val seriesGlossary = remember(allMangaGlossaries, mangaId) {
        ReaderGlossaryProcessor.readMangaGlossary(allMangaGlossaries, mangaId)
    }

    var testingKey by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ReaderOcrAndTranslator.ApiKeyTestResult?>(null) }
    var extractingGlossary by remember { mutableStateOf(false) }
    var glossaryExtractNotice by remember { mutableStateOf<String?>(null) }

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
        label = "Remember ON/OFF, language & style profile per manga",
        pref = prefs.autoTranslatePerMangaMode,
    )

    val seriesSuffix = if (perMangaMode && mangaId > 0L) " (this series)" else ""

    ChipSectionHeader("Source language$seriesSuffix")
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

    if (activeEngine.requiresUserApiKey || activeEngine == TranslateEngine.LOCAL_OLLAMA) {
        Text(
            text = when (activeEngine) {
                TranslateEngine.LOCAL_OLLAMA ->
                    "Connects to Ollama, LM Studio, or Sugoi/Kotoba on your PC/LAN " +
                        "(free & private, no key required). Falls back to Free Online if unreachable."
                TranslateEngine.DEEPL ->
                    "Provide your DeepL API key — OR tap DeepLX LAN below to use a free " +
                        "self-hosted LAN server with no key."
                else ->
                    "Provide your own ${activeEngine.label} API key (stored only on your device). " +
                        "Falls back to Free Online if blank."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        )

        if (activeEngine == TranslateEngine.OPENAI) {
            ChipFlow {
                OPENAI_PRESETS.forEach { preset ->
                    SuggestionChip(
                        onClick = {
                            prefs.autoTranslateApiBaseUrl.set(preset.baseUrl)
                            prefs.autoTranslateApiModel.set(preset.model)
                            testResult = null
                        },
                        label = { Text(preset.label) },
                    )
                }
            }
        } else if (activeEngine == TranslateEngine.LOCAL_OLLAMA) {
            ChipFlow {
                LOCAL_LLM_PRESETS.forEach { preset ->
                    SuggestionChip(
                        onClick = {
                            prefs.autoTranslateApiBaseUrl.set(preset.baseUrl)
                            prefs.autoTranslateApiModel.set(preset.model)
                            testResult = null
                        },
                        label = { Text(preset.label) },
                    )
                }
            }
        } else if (activeEngine == TranslateEngine.DEEPL) {
            ChipFlow {
                SuggestionChip(
                    onClick = {
                        prefs.autoTranslateApiBaseUrl.set("http://192.168.1.100:1188/translate")
                        testResult = null
                    },
                    label = { Text("DeepLX LAN (no key)") },
                )
                SuggestionChip(
                    onClick = {
                        prefs.autoTranslateApiBaseUrl.set("")
                        testResult = null
                    },
                    label = { Text("Official DeepL") },
                )
            }
        }

        if (activeEngine.requiresUserApiKey) {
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
        }

        if (activeEngine.supportsVision) {
            CheckboxItem(
                label = "Vision AI mode (read image & fix kanji OCR)",
                pref = prefs.autoTranslateVisionMode,
            )
            if (visionMode) {
                CheckboxItem(
                    label = "Smart hybrid (Vision only on dense/tricky/garbled pages)",
                    pref = prefs.autoTranslateHybridVision,
                )
            }
        }

        if (isLlmEngine) {
            OutlinedTextField(
                value = apiModel,
                onValueChange = { prefs.autoTranslateApiModel.set(it.trim()) },
                label = {
                    Text(
                        if (activeEngine == TranslateEngine.LOCAL_OLLAMA) {
                            "Local model (e.g. qwen2.5:7b)"
                        } else {
                            "Model (optional)"
                        },
                    )
                },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
            )
        }

        if (activeEngine.usesCustomEndpoint) {
            OutlinedTextField(
                value = apiBaseUrl,
                onValueChange = { prefs.autoTranslateApiBaseUrl.set(it.trim()) },
                label = {
                    Text(
                        if (activeEngine == TranslateEngine.LOCAL_OLLAMA) {
                            "LAN endpoint (e.g. http://192.168.1.10:11434/v1)"
                        } else {
                            "Custom base URL (optional)"
                        },
                    )
                },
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
            Text(
                when {
                    testingKey -> "Testing ${activeEngine.label}…"
                    activeEngine == TranslateEngine.LOCAL_OLLAMA -> "Test local LLM connection"
                    else -> "Test connection / API key"
                },
            )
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

    ChipSectionHeader("Dialogue tone$seriesSuffix")
    ChipFlow {
        TranslateTonePreset.entries.forEach { preset ->
            FilterChip(
                selected = effectiveTone.id == preset.id,
                onClick = {
                    if (perMangaMode && mangaId > 0L) {
                        val updated = ReaderMangaSettingsStore.write(mangaSettingsJson, mangaId) {
                            it.copy(tonePresetId = preset.id)
                        }
                        prefs.autoTranslateMangaSettings.set(updated)
                    } else {
                        prefs.autoTranslateTonePreset.set(preset.id)
                    }
                },
                label = { Text(preset.label) },
            )
        }
    }

    ChipSectionHeader("Sound effects (SFX)$seriesSuffix")
    ChipFlow {
        TranslateSfxMode.entries.forEach { mode ->
            FilterChip(
                selected = effectiveSfxMode.id == mode.id,
                onClick = {
                    if (perMangaMode && mangaId > 0L) {
                        val updated = ReaderMangaSettingsStore.write(mangaSettingsJson, mangaId) {
                            it.copy(sfxModeId = mode.id)
                        }
                        prefs.autoTranslateMangaSettings.set(updated)
                    } else {
                        prefs.autoTranslateSfxMode.set(mode.id)
                        prefs.autoTranslateFilterSfx.set(mode == TranslateSfxMode.SKIP)
                    }
                },
                label = { Text(mode.label) },
            )
        }
    }

    ChipSectionHeader("Character & term glossary (aliases: A|B=Name)")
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
            placeholder = { Text("五条悟|五条先生=Gojo, 領域展開=Domain Expansion") },
            maxLines = 3,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        )
        if (isLlmEngine) {
            OutlinedButton(
                enabled = !extractingGlossary,
                onClick = {
                    extractingGlossary = true
                    glossaryExtractNotice = null
                    scope.launch {
                        val added = onAutoDetectGlossary()
                        glossaryExtractNotice = if (added > 0) {
                            "Added $added character/term entries to series glossary!"
                        } else {
                            "No new character names detected (check LLM key/connection)"
                        }
                        extractingGlossary = false
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 2.dp),
            ) {
                Text(if (extractingGlossary) "Scanning chapter for names…" else "Auto-detect character names (LLM)")
            }
            glossaryExtractNotice?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 2.dp),
                )
            }
        }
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
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 2.dp),
    ) {
        OutlinedButton(
            onClick = onExportGlossaries,
            modifier = Modifier.weight(1f),
        ) {
            Text("Export .json")
        }
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedButton(
            onClick = onImportGlossaries,
            modifier = Modifier.weight(1f),
        ) {
            Text("Import .json")
        }
    }

    ChipSectionHeader("Comic lettering font$seriesSuffix")
    ChipFlow {
        TranslateFontStyle.entries.forEach { style ->
            FilterChip(
                selected = effectiveFont.id == style.id,
                onClick = {
                    if (perMangaMode && mangaId > 0L) {
                        val updated = ReaderMangaSettingsStore.write(mangaSettingsJson, mangaId) {
                            it.copy(fontStyleId = style.id)
                        }
                        prefs.autoTranslateMangaSettings.set(updated)
                    } else {
                        prefs.autoTranslateFontStyle.set(style.id)
                    }
                },
                label = { Text(style.label) },
            )
        }
    }
    if (effectiveFont == TranslateFontStyle.CUSTOM || !hasCustomFont) {
        OutlinedButton(
            onClick = onImportCustomFont,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        ) {
            Text(
                if (hasCustomFont) {
                    "Replace custom .ttf / .otf font (loaded)"
                } else {
                    "Import custom .ttf / .otf comic font"
                },
            )
        }
    }

    CheckboxItem(label = "Strip Japanese furigana", pref = prefs.autoTranslateFilterFurigana)
    CheckboxItem(label = "2× small-text, dark-bubble & rotated OCR boost", pref = prefs.autoTranslateSmallTextBoost)
    CheckboxItem(
        label = "ALL-CAPS manga lettering$seriesSuffix",
        checked = effectiveAllCaps,
        onClick = {
            val next = !effectiveAllCaps
            if (perMangaMode && mangaId > 0L) {
                val updated = ReaderMangaSettingsStore.write(mangaSettingsJson, mangaId) {
                    it.copy(allCaps = next)
                }
                prefs.autoTranslateMangaSettings.set(updated)
            } else {
                prefs.autoTranslateAllCaps.set(next)
            }
        },
    )

    SliderItem(
        value = fontScale,
        valueRange = 80..140,
        steps = 11,
        label = "Text size scale",
        valueString = "$fontScale%",
        onChange = { prefs.autoTranslateFontScale.set(it) },
        pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    )

    ChipSectionHeader("Performance & automation")
    CheckboxItem(
        label = "Auto-translate newly downloaded chapters offline",
        pref = prefs.autoTranslateOnDownload,
    )
    CheckboxItem(
        label = "Wi-Fi only pre-translation, downloads & Vision AI",
        pref = prefs.autoTranslateWifiOnlyPreload,
    )
    SliderItem(
        value = cacheMaxMb.coerceIn(50, 1000),
        valueRange = 50..1000,
        steps = 18,
        label = "Temp cache limit",
        valueString = "$cacheMaxMb MB",
        onChange = { prefs.autoTranslateCacheMaxMb.set(it) },
        pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    )
    if (cacheStats != null) {
        val tempMb = String.format(Locale.US, "%.1f", cacheStats.tempBytes / (1024f * 1024f))
        val savedMb = String.format(Locale.US, "%.1f", cacheStats.savedBytes / (1024f * 1024f))
        Text(
            text = "Temp: $tempMb MB (${cacheStats.tempCount} pages) · " +
                "Saved offline: $savedMb MB (${cacheStats.savedCount} pages)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        )
    }

    if (effectiveEnabled) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        ) {
            OutlinedButton(
                onClick = onEditCurrentPageBubbles,
                modifier = Modifier.weight(1f),
            ) {
                Text("Edit bubbles")
            }
            Spacer(modifier = Modifier.width(8.dp))
            OutlinedButton(
                onClick = onCompareCurrentPage,
                modifier = Modifier.weight(1f),
            ) {
                Text("Compare split")
            }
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

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 2.dp),
    ) {
        OutlinedButton(
            onClick = onClearTempCacheAndReload,
            modifier = Modifier.weight(1f),
        ) {
            Text("Clear temp cache")
        }
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedButton(
            onClick = onClearAllCacheAndReload,
            modifier = Modifier.weight(1f),
        ) {
            Text("Clear all")
        }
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
