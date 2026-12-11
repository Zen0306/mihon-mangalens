package eu.kanade.presentation.reader.settings

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import eu.kanade.tachiyomi.ui.reader.translate.ComparePageData
import eu.kanade.tachiyomi.ui.reader.translate.SavedBubbleRecord
import eu.kanade.tachiyomi.ui.reader.translate.TranslateSourceLang
import eu.kanade.tachiyomi.util.system.copyToClipboard
import java.net.URLEncoder
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen interactive split-curtain Raw vs Translated comparator & tap-a-bubble inspector:
 * - Drag horizontally anywhere to wipe cleanly between Raw (left) and Redrawn Translated (right)
 * - Tap any speech bubble directly on the page to inspect its original text, translation, copy, or
 *   look up words in Jisho / Naver / MDBG dictionary.
 */
@Composable
fun CompareSplitDialog(
    data: ComparePageData,
    onDismissRequest: () -> Unit,
    onOpenBubbleEditor: () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val rawImage = remember(data) { data.rawBitmap.asImageBitmap() }
    val translatedImage = remember(data) { data.translatedBitmap.asImageBitmap() }

    var splitFraction by remember { mutableFloatStateOf(0.5f) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var inspectedBubble by remember { mutableStateOf<SavedBubbleRecord?>(null) }

    DisposableEffect(data) {
        onDispose {
            if (!data.rawBitmap.isRecycled) data.rawBitmap.recycle()
            if (!data.translatedBitmap.isRecycled) data.translatedBitmap.recycle()
        }
    }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { containerSize = it }
                    .pointerInput(containerSize) {
                        detectHorizontalDragGestures { change, dragAmount ->
                            change.consume()
                            val w = containerSize.width.coerceAtLeast(1)
                            splitFraction = (splitFraction + dragAmount / w).coerceIn(0.02f, 0.98f)
                        }
                    }
                    .pointerInput(containerSize, data) {
                        detectTapGestures { tapOffset ->
                            val bubbles = data.metadata?.bubbles.orEmpty()
                            if (bubbles.isEmpty() || containerSize.width <= 0 ||
                                containerSize.height <= 0
                            ) {
                                return@detectTapGestures
                            }
                            val imgW = data.rawBitmap.width.toFloat().coerceAtLeast(1f)
                            val imgH = data.rawBitmap.height.toFloat().coerceAtLeast(1f)
                            val scale = min(containerSize.width / imgW, containerSize.height / imgH)
                            val drawnW = imgW * scale
                            val drawnH = imgH * scale
                            val leftPad = (containerSize.width - drawnW) / 2f
                            val topPad = (containerSize.height - drawnH) / 2f
                            val bx = (tapOffset.x - leftPad) / scale
                            val by = (tapOffset.y - topPad) / scale

                            // Metadata coordinates live in full decoded bitmap space; normalize against rawBitmap bounds
                            val maxMetaX = bubbles.maxOf { it.right }.coerceAtLeast(1)
                            val maxMetaY = bubbles.maxOf { it.bottom }.coerceAtLeast(1)
                            val coordScaleX = if (maxMetaX > imgW * 1.15f) maxMetaX / imgW else 1f
                            val coordScaleY = if (maxMetaY > imgH * 1.15f) maxMetaY / imgH else 1f
                            val sx = bx * coordScaleX
                            val sy = by * coordScaleY

                            val hit = bubbles.firstOrNull { b ->
                                sx >= b.left - 24 && sx <= b.right + 24 && sy >= b.top - 24 && sy <= b.bottom + 24
                            }
                            inspectedBubble = hit
                        }
                    },
            ) {
                // Base layer: Translated redrawn page (right side)
                Image(
                    bitmap = translatedImage,
                    contentDescription = "Translated page",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )

                // Clipped overlay: Original raw page (left side up to splitFraction)
                Image(
                    bitmap = rawImage,
                    contentDescription = "Raw page",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .drawWithContent {
                            clipRect(right = size.width * splitFraction) {
                                this@drawWithContent.drawContent()
                            }
                        },
                )

                // Vertical curtain divider line & drag thumb
                if (containerSize.width > 0) {
                    val xPx = (containerSize.width * splitFraction).roundToInt()
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(xPx - 1, 0) }
                            .width(2.dp)
                            .fillMaxSize()
                            .background(Color.White.copy(alpha = 0.9f)),
                    )
                    val thumbHalf = with(density) { 18.dp.roundToPx() }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .offset { IntOffset(xPx - thumbHalf, containerSize.height / 2 - thumbHalf) }
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                    ) {
                        Text(
                            text = "⇄",
                            color = MaterialTheme.colorScheme.onPrimary,
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
            }

            // Top HUD bar
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(12.dp)
                    .fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Raw  ⇄  Translated (p.${data.page.index + 1})",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = "Drag curtain to compare · Tap any bubble to inspect",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = {
                        onDismissRequest()
                        onOpenBubbleEditor()
                    }) {
                        Text("Edit")
                    }
                    TextButton(onClick = onDismissRequest) {
                        Text("Close")
                    }
                }
            }

            // Bottom Tap-a-Bubble inspection card (language learner quick lookup)
            val bubble = inspectedBubble
            if (bubble != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
                    shape = RoundedCornerShape(18.dp),
                    tonalElevation = 6.dp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(12.dp)
                        .fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = bubble.originalText,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = bubble.translatedText,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { context.copyToClipboard(bubble.originalText, bubble.originalText) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Copy Raw")
                            }
                            OutlinedButton(
                                onClick = {
                                    val encoded = URLEncoder.encode(bubble.originalText, "UTF-8")
                                    val url = when (data.sourceLang) {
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
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Dictionary")
                            }
                            TextButton(onClick = { inspectedBubble = null }) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }
        }
    }
}
