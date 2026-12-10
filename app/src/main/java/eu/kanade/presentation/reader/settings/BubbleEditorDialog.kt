package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.translate.PageTranslationMetadata
import eu.kanade.tachiyomi.ui.reader.translate.SavedBubbleRecord

@Composable
fun BubbleEditorDialog(
    metadata: PageTranslationMetadata,
    mangaTitle: String?,
    onDismissRequest: () -> Unit,
    onApplyEdits: (List<SavedBubbleRecord>) -> Unit,
    onRetranslatePage: () -> Unit,
    onAddGlossaryEntry: (source: String, target: String) -> Unit,
) {
    val draftTexts = remember(metadata) {
        mutableStateListOf<String>().apply {
            addAll(metadata.bubbles.map { it.translatedText })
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
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                metadata.bubbles.forEachIndexed { idx, bubble ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "#${idx + 1} · ${bubble.originalText}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = draftTexts.getOrElse(idx) { bubble.translatedText },
                            onValueChange = { updated ->
                                if (idx < draftTexts.size) draftTexts[idx] = updated
                            },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 3,
                        )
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
                    val updated = metadata.bubbles.mapIndexed { idx, b ->
                        b.copy(translatedText = draftTexts.getOrElse(idx) { b.translatedText }.trim())
                    }
                    onApplyEdits(updated)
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
