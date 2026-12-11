package eu.kanade.presentation.more.settings.screen

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.ui.reader.translate.ReaderBubbleRedrawer
import eu.kanade.tachiyomi.ui.reader.translate.ReaderOcrAndTranslator
import eu.kanade.tachiyomi.ui.reader.translate.TranslateEngine
import eu.kanade.tachiyomi.ui.reader.translate.TranslateFontStyle
import eu.kanade.tachiyomi.ui.reader.translate.TranslateHonorificMode
import eu.kanade.tachiyomi.ui.reader.translate.TranslateSfxMode
import eu.kanade.tachiyomi.ui.reader.translate.TranslateSourceLang
import eu.kanade.tachiyomi.ui.reader.translate.TranslateTargetLang
import eu.kanade.tachiyomi.ui.reader.translate.TranslateTonePreset
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.util.collectAsState
import java.util.Locale

private data class GlobalProviderPreset(val label: String, val baseUrl: String, val model: String)

private val GLOBAL_OPENAI_PRESETS = listOf(
    GlobalProviderPreset("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
    GlobalProviderPreset("OpenRouter", "https://openrouter.ai/api/v1", "google/gemini-2.0-flash-001"),
    GlobalProviderPreset("Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"),
    GlobalProviderPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
)

private val GLOBAL_LOCAL_PRESETS = listOf(
    GlobalProviderPreset("Ollama LAN", "http://192.168.1.100:11434/v1", "qwen2.5:7b"),
    GlobalProviderPreset("LM Studio LAN", "http://192.168.1.100:1234/v1", "local-model"),
    GlobalProviderPreset("Sugoi / Kotoba LAN", "http://192.168.1.100:14366/v1", "sugoi-v4"),
)

@Serializable
data object SettingsTranslateScreen : NavKey {

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun Content() {
        val navigator = LocalNavigator.current
        val context = LocalContext.current
        val prefs = remember { context.appGraph.readerPreferences }
        val translator = remember { context.appGraph.readerPageTranslator }
        val scope = rememberCoroutineScope()

        val sourceCode by prefs.autoTranslateSourceLang.collectAsState()
        val targetCode by prefs.autoTranslateTargetLang.collectAsState()
        val engineId by prefs.autoTranslateEngine.collectAsState()
        val fontId by prefs.autoTranslateFontStyle.collectAsState()
        val fontScale by prefs.autoTranslateFontScale.collectAsState()
        val honorificId by prefs.autoTranslateHonorifics.collectAsState()
        val toneId by prefs.autoTranslateTonePreset.collectAsState()
        val sfxModeId by prefs.autoTranslateSfxMode.collectAsState()
        val visionMode by prefs.autoTranslateVisionMode.collectAsState()
        val cacheMaxMb by prefs.autoTranslateCacheMaxMb.collectAsState()
        val apiModel by prefs.autoTranslateApiModel.collectAsState()
        val apiBaseUrl by prefs.autoTranslateApiBaseUrl.collectAsState()
        val globalGlossary by prefs.autoTranslateGlossary.collectAsState()

        val activeEngine = TranslateEngine.fromId(engineId)
        var testingKey by remember { mutableStateOf(false) }
        var testResult by remember { mutableStateOf<ReaderOcrAndTranslator.ApiKeyTestResult?>(null) }
        var statsTick by remember { mutableIntStateOf(0) }
        var fontTick by remember { mutableIntStateOf(0) }

        val cacheStats = remember(statsTick) { translator.getCacheStats() }
        val hasCustomFont = remember(fontTick) { ReaderBubbleRedrawer.hasCustomFont(context) }

        val pickFontLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val ok = translator.importCustomFont(uri)
                fontTick++
                context.toast(if (ok) "Custom comic font loaded!" else "Select a valid .ttf or .otf font")
            }
        }

        val pickGlossaryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val count = translator.importGlossariesFromUri(uri)
                context.toast(if (count > 0) "Imported $count glossary section(s)" else "Invalid glossary JSON")
            }
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = "Auto-Translate (MangaLens)",
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 24.dp),
            ) {
                CheckboxItem(label = "Enable Auto-Translate by default", pref = prefs.autoTranslateEnabled)
                CheckboxItem(
                    label = "Remember ON/OFF, language & style profile per manga",
                    pref = prefs.autoTranslatePerMangaMode,
                )
                CheckboxItem(
                    label = "Auto-translate newly downloaded chapters offline",
                    pref = prefs.autoTranslateOnDownload,
                )
                CheckboxItem(
                    label = "Wi-Fi only pre-translation, downloads & Vision AI",
                    pref = prefs.autoTranslateWifiOnlyPreload,
                )

                SectionLabel("Default source language")
                SettingsChipRow {
                    TranslateSourceLang.entries.forEach { lang ->
                        FilterChip(
                            selected = sourceCode == lang.code,
                            onClick = { prefs.autoTranslateSourceLang.set(lang.code) },
                            label = { Text(lang.label) },
                        )
                    }
                }

                SectionLabel("Translate into")
                SettingsChipRow {
                    TranslateTargetLang.entries.forEach { lang ->
                        FilterChip(
                            selected = targetCode == lang.code,
                            onClick = { prefs.autoTranslateTargetLang.set(lang.code) },
                            label = { Text(lang.shortBadge) },
                        )
                    }
                }

                SectionLabel("Translation engine")
                SettingsChipRow {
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
                    if (activeEngine == TranslateEngine.OPENAI) {
                        SettingsChipRow {
                            GLOBAL_OPENAI_PRESETS.forEach { p ->
                                SuggestionChip(
                                    onClick = {
                                        prefs.autoTranslateApiBaseUrl.set(p.baseUrl)
                                        prefs.autoTranslateApiModel.set(p.model)
                                        testResult = null
                                    },
                                    label = { Text(p.label) },
                                )
                            }
                        }
                    } else if (activeEngine == TranslateEngine.LOCAL_OLLAMA) {
                        SettingsChipRow {
                            GLOBAL_LOCAL_PRESETS.forEach { p ->
                                SuggestionChip(
                                    onClick = {
                                        prefs.autoTranslateApiBaseUrl.set(p.baseUrl)
                                        prefs.autoTranslateApiModel.set(p.model)
                                        testResult = null
                                    },
                                    label = { Text(p.label) },
                                )
                            }
                        }
                    } else if (activeEngine == TranslateEngine.DEEPL) {
                        SettingsChipRow {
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
                        var hideKey by remember { mutableStateOf(true) }
                        LaunchedEffect(apiKeyState.text) {
                            prefs.autoTranslateApiKey.set(apiKeyState.text.toString().trim())
                        }
                        OutlinedSecureTextField(
                            state = apiKeyState,
                            label = { Text("Your ${activeEngine.label} API key") },
                            trailingIcon = {
                                IconButton(onClick = { hideKey = !hideKey }) {
                                    Icon(
                                        imageVector = if (hideKey) {
                                            MaterialSymbols.RoundedFilled.Visibility
                                        } else {
                                            MaterialSymbols.RoundedFilled.VisibilityOff
                                        },
                                        contentDescription = null,
                                    )
                                }
                            },
                            textObfuscationMode = if (hideKey) {
                                TextObfuscationMode.Hidden
                            } else {
                                TextObfuscationMode.Visible
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }

                    if (activeEngine.supportsVision) {
                        CheckboxItem(
                            label = "Vision AI mode (read image & fix kanji OCR)",
                            pref = prefs.autoTranslateVisionMode,
                        )
                        if (visionMode) {
                            CheckboxItem(
                                label = "Smart hybrid (Vision only on dense/tricky pages)",
                                pref = prefs.autoTranslateHybridVision,
                            )
                        }
                    }

                    if (
                        activeEngine == TranslateEngine.GEMINI ||
                        activeEngine == TranslateEngine.OPENAI ||
                        activeEngine == TranslateEngine.LOCAL_OLLAMA
                    ) {
                        OutlinedTextField(
                            value = apiModel,
                            onValueChange = { prefs.autoTranslateApiModel.set(it.trim()) },
                            label = { Text("Model (optional)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }

                    if (activeEngine.usesCustomEndpoint) {
                        OutlinedTextField(
                            value = apiBaseUrl,
                            onValueChange = { prefs.autoTranslateApiBaseUrl.set(it.trim()) },
                            label = { Text("Base URL / LAN endpoint") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }

                    OutlinedButton(
                        enabled = !testingKey,
                        onClick = {
                            testingKey = true
                            testResult = null
                            scope.launch {
                                testResult = translator.testCurrentApiKey(0L)
                                testingKey = false
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        Text(if (testingKey) "Testing connection…" else "Test connection")
                    }
                    testResult?.let { probe ->
                        Text(
                            text = probe.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (probe.ok) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                        )
                    }
                }

                SectionLabel("Default honorifics, tone & SFX")
                SettingsChipRow {
                    TranslateHonorificMode.entries.forEach { m ->
                        FilterChip(
                            selected = honorificId == m.id,
                            onClick = { prefs.autoTranslateHonorifics.set(m.id) },
                            label = { Text(m.label) },
                        )
                    }
                }
                SettingsChipRow {
                    TranslateTonePreset.entries.forEach { t ->
                        FilterChip(
                            selected = toneId == t.id,
                            onClick = { prefs.autoTranslateTonePreset.set(t.id) },
                            label = { Text(t.label) },
                        )
                    }
                }
                SettingsChipRow {
                    TranslateSfxMode.entries.forEach { s ->
                        FilterChip(
                            selected = sfxModeId == s.id,
                            onClick = {
                                prefs.autoTranslateSfxMode.set(s.id)
                                prefs.autoTranslateFilterSfx.set(s == TranslateSfxMode.SKIP)
                            },
                            label = { Text(s.label) },
                        )
                    }
                }

                SectionLabel("Global glossary & JSON backup (aliases: A|B=Name)")
                OutlinedTextField(
                    value = globalGlossary,
                    onValueChange = { prefs.autoTranslateGlossary.set(it) },
                    label = { Text("Global glossary (all manga)") },
                    placeholder = { Text("先輩=Senpai, 五条悟|五条先生=Gojo") },
                    maxLines = 3,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val path = translator.exportGlossariesToDownloads()
                                context.toast(if (path != null) "Exported to $path" else "Export failed")
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Export .json")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = { pickGlossaryLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Import .json")
                    }
                }

                SectionLabel("Default comic lettering font")
                SettingsChipRow {
                    TranslateFontStyle.entries.forEach { style ->
                        FilterChip(
                            selected = fontId == style.id,
                            onClick = { prefs.autoTranslateFontStyle.set(style.id) },
                            label = { Text(style.label) },
                        )
                    }
                }
                OutlinedButton(
                    onClick = {
                        pickFontLauncher.launch(
                            arrayOf("font/*", "application/x-font-ttf", "application/x-font-otf", "*/*"),
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text(
                        if (hasCustomFont) {
                            "Replace custom .ttf / .otf font (loaded)"
                        } else {
                            "Import custom .ttf / .otf font"
                        },
                    )
                }

                CheckboxItem(label = "Strip Japanese furigana", pref = prefs.autoTranslateFilterFurigana)
                CheckboxItem(
                    label = "2× small-text, dark-bubble & rotated OCR boost",
                    pref = prefs.autoTranslateSmallTextBoost,
                )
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

                SectionLabel("Cache storage")
                SliderItem(
                    value = cacheMaxMb.coerceIn(50, 1000),
                    valueRange = 50..1000,
                    steps = 18,
                    label = "Temp cache limit",
                    valueString = "$cacheMaxMb MB",
                    onChange = { prefs.autoTranslateCacheMaxMb.set(it) },
                    pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                )
                val tempMb = String.format(Locale.US, "%.1f", cacheStats.tempBytes / (1024f * 1024f))
                val savedMb = String.format(Locale.US, "%.1f", cacheStats.savedBytes / (1024f * 1024f))
                Text(
                    text = "Temp: $tempMb MB (${cacheStats.tempCount} pages) · " +
                        "Saved offline: $savedMb MB (${cacheStats.savedCount} pages)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            translator.clearCache(includePermanentSaved = false)
                            statsTick++
                            context.toast("Cleared temp cache")
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Clear temp")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            translator.clearCache(includePermanentSaved = true)
                            statsTick++
                            context.toast("Cleared all translation cache")
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Clear all")
                    }
                }
            }
        }
    }

    @Composable
    private fun SectionLabel(title: String) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
        )
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun SettingsChipRow(content: @Composable () -> Unit) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        ) {
            content()
        }
    }
}
