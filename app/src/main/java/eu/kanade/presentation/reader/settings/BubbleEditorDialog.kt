package eu.kanade.presentation.reader.settings

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import eu.kanade.tachiyomi.ui.reader.translate.PageTranslationMetadata
import eu.kanade.tachiyomi.ui.reader.translate.SavedBubbleRecord
import eu.kanade.tachiyomi.ui.reader.translate.TranslateSourceLang
import eu.kanade.tachiyomi.util.system.copyToClipboard
import java.net.URLEncoder

private val STYLE_OPTIONS = listOf(
    "auto" to "Auto",
    "shout" to "Shout",
    "thought" to "Thought",
    "narration" to "Box",
    "sfx" to "SFX",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BubbleEditorDialog(
    metadata: PageTranslationMetadata,
    mangaTitle: String?,
    sourceLang: TranslateSourceLang = TranslateSourceLang.JAPANESE,
    onDismissRequest: () -> Unit,
    onApplyEdits: (List<SavedBubbleRecord>) -> Unit,
    onRetranslatePage: () -> Unit,
    onAddGlossaryEntry: (source: String, target: String) -> Unit,
) {
    val context = LocalContext.current
    val draftRecords = remember(metadata) {
        mutableStateListOf<SavedBubbleRecord>().apply {
            addAll(metadata.bubbles)
        }
    }
    var quickSrc by remember { mutableStateOf("") }
    var quickDst by remember { mutableStateOf("") }
    var glossarySavedNotice by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Column {
                Text("Edit Page ${metadata.pageIndex + 1} Bubbles")
                Text(
                    text = "${metadata.bubbles.size} bubbles · ${metadata.engineLabel}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                draftRecords.forEachIndexed { idx, bubble ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "#${idx + 1} · ${bubble.originalText}",
                                style = MaterialTheme.typography.labelMedium,
                                textDecoration = if (bubble.deleted) TextDecoration.LineThrough else null,
                                color = if (bubble.deleted) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { context.copyToClipboard(bubble.originalText, bubble.originalText) },
                            ) {
                                Text("Copy")
                            }
                            TextButton(
                                onClick = {
                                    val encoded = URLEncoder.encode(bubble.originalText, "UTF-8")
                                    val url = when (sourceLang) {
                                        TranslateSourceLang.KOREAN ->
                                            "https://en.dict.naver.com/#/search?query=$encoded"
                                        TranslateSourceLang.CHINESE ->
                                            "https://www.mdbg.net/chinese/dictionary?page=worddict&wdqb=$encoded"
                                        else -> "https://jisho.org/search/$encoded"
                                    }
                                    val _ = runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                                    }
                                },
                            ) {
                                Text("Dict")
                            }
                            TextButton(
                                onClick = {
                                    draftRecords[idx] = bubble.copy(deleted = !bubble.deleted)
                                },
                            ) {
                                Text(if (bubble.deleted) "Restore" else "Hide")
                            }
                        }

                        if (!bubble.deleted) {
                            OutlinedTextField(
                                value = bubble.translatedText,
                                onValueChange = { updated ->
                                    draftRecords[idx] = bubble.copy(translatedText = updated)
                                },
                                modifier = Modifier.fillMaxWidth(),
                                maxLines = 3,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Size ${bubble.fontScalePercent}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            val next = (bubble.fontScalePercent - 10).coerceAtLeast(70)
                                            draftRecords[idx] = bubble.copy(fontScalePercent = next)
                                        },
                                    ) {
                                        Text("A-")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            val next = (bubble.fontScalePercent + 10).coerceAtMost(150)
                                            draftRecords[idx] = bubble.copy(fontScalePercent = next)
                                        },
                                    ) {
                                        Text("A+")
                                    }
                                }
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                STYLE_OPTIONS.forEach { (id, label) ->
                                    FilterChip(
                                        selected = bubble.styleOverride == id,
                                        onClick = { draftRecords[idx] = bubble.copy(styleOverride = id) },
                                        label = { Text(label) },
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = "Hidden — original raw artwork will be preserved",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                Text(
                    text = "Quick-lock a term in ${mangaTitle?.take(22) ?: "this series"} glossary",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = quickSrc,
                        onValueChange = { quickSrc = it },
                        label = { Text("Original") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    OutlinedTextField(
                        value = quickDst,
                        onValueChange = { quickDst = it },
                        label = { Text("Locked English") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedButton(
                    onClick = {
                        val s = quickSrc.trim()
                        val d = quickDst.trim()
                        if (s.isNotEmpty() && d.isNotEmpty()) {
                            onAddGlossaryEntry(s, d)
                            glossarySavedNotice = "Added $s=$d"
                            quickSrc = ""
                            quickDst = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(glossarySavedNotice ?: "Save term to series glossary")
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleaned = draftRecords.map { it.copy(translatedText = it.translatedText.trim()) }
                    onApplyEdits(cleaned)
                },
            ) {
                Text("Redraw")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onRetranslatePage) {
                    Text("Re-scan")
                }
                TextButton(onClick = onDismissRequest) {
                    Text("Close")
                }
            }
        },
    )
}
