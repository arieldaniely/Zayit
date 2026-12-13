package io.github.kdroidfilter.seforimapp.features.bookcontent.ui.panels.bookcontent.views

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathHitTester
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.referenceLinkUnderline(
    text: AnnotatedString,
    textLayout: () -> TextLayoutResult?,
): Modifier {
    val links =
        remember(text) {
            text.getLinkAnnotations(0, text.length).filter { it.item is LinkAnnotation.Url }
        }
    if (links.isEmpty()) return this

    var pointer by remember(text) { mutableStateOf<Offset?>(null) }
    return onPointerEvent(PointerEventType.Enter) { pointer = it.changes.firstOrNull()?.position }
        .onPointerEvent(PointerEventType.Move) { pointer = it.changes.firstOrNull()?.position }
        .onPointerEvent(PointerEventType.Exit) { pointer = null }
        .drawWithCache {
            val layout = textLayout() ?: return@drawWithCache onDrawBehind {}
            if (layout.layoutInput.text.text != text.text) return@drawWithCache onDrawBehind {}
            val underlines by lazy(LazyThreadSafetyMode.NONE) {
                val visibleEnd = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
                links.mapNotNull { range ->
                    val end = range.end.coerceAtMost(visibleEnd)
                    val color =
                        range.item.styles
                            ?.style
                            ?.color ?: return@mapNotNull null
                    if (range.start >= end) return@mapNotNull null
                    val path = layout.getPathForRange(range.start, end)
                    val hit = PathHitTester().apply { updatePath(path) }
                    Triple(hit, path, color)
                }
            }
            val stroke = 1.dp.toPx()
            onDrawBehind {
                val position = pointer ?: return@onDrawBehind
                val (_, path, color) = underlines.firstOrNull { position in it.first } ?: return@onDrawBehind
                val bounds = path.getBounds()
                val firstRow = layout.getLineForVerticalPosition(bounds.top)
                val lastRow = layout.getLineForVerticalPosition(bounds.bottom - 0.5f)
                // A row's baseline is shared by all its runs, regardless of their font style or size.
                clipPath(path) {
                    for (row in firstRow..lastRow) {
                        val y = minOf(layout.getLineBaseline(row) + 3.dp.toPx(), layout.getLineBottom(row) - stroke / 2)
                        drawLine(color, Offset(bounds.left, y), Offset(bounds.right, y), strokeWidth = stroke)
                    }
                }
            }
        }
}
