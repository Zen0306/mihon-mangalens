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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.TabbedDialogPaddings
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import eu.kanade.tachiyomi.ui.reader.translate.TranslateEngine
import eu.kanade.tachiyomi.ui.reader.translate.TranslateFontStyle
import eu.kanade.tachiyomi.ui.reader.translate.TranslateSourceLang
import eu.kanade.tachiyomi.ui.reader.translate.TranslateTargetLang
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
    onApplyAndReload: () -> Unit,
    onClearCacheAndReload: () -> Unit,
) {
    val prefs = viewModel.preferences
    val sourceCode by prefs.autoTranslateSourceLang.collectAsState()
    val targetCode by prefs.autoTranslateTargetLang.collectAsState()
    val engineId by prefs.autoTranslateEngine.collectAsState()
    val fontId by prefs.autoTranslateFontStyle.collectAsState()
    val fontScale by prefs.autoTranslateFontScale.collectAsState()
    val apiModel by prefs.autoTranslateApiModel.collectAsState()
    val apiBaseUrl by prefs.autoTranslateApiBaseUrl.collectAsState()
    val glossary by prefs.autoTranslateGlossary.collectAsState()

    val activeEngine = TranslateEngine.fromId(engineId)

    CheckboxItem(
        label = "Auto-translate & redraw pages",
        pref = prefs.autoTranslateEnabled,
    )

    ChipSectionHeader("Source language")
    ChipFlow {
        TranslateSourceLang.entries.forEach { lang ->
            FilterChip(
                selected = sourceCode == lang.code,
                onClick = { prefs.autoTranslateSourceLang.set(lang.code) },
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
                onClick = { prefs.autoTranslateEngine.set(engine.id) },
                label = { Text(engine.label) },
            )
        }
    }

    if (activeEngine != TranslateEngine.FREE_ONLINE) {
        val apiKeyState = rememberTextFieldState(initialText = prefs.autoTranslateApiKey.get())
        var hideApiKey by remember { mutableStateOf(true) }
        LaunchedEffect(apiKeyState.text) {
            prefs.autoTranslateApiKey.set(apiKeyState.text.toString().trim())
        }
        OutlinedSecureTextField(
            state = apiKeyState,
            label = { Text("API key") },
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
        OutlinedTextField(
            value = glossary,
            onValueChange = { prefs.autoTranslateGlossary.set(it) },
            label = { Text("Glossary (e.g. ルフィ=Luffy)") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 4.dp),
        )
    }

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
    CheckboxItem(label = "2× small-text kanji boost", pref = prefs.autoTranslateSmallTextBoost)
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

    Button(
        onClick = onApplyAndReload,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TabbedDialogPaddings.Horizontal, vertical = 6.dp),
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
