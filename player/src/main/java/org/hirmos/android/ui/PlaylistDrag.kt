package org.hirmos.android.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import org.hirmos.android.network.PlaylistActions
import org.hirmos.android.network.PlaylistEditor
import org.hirmos.android.network.PlaylistEntry
import org.hirmos.android.network.PlaylistPage
import org.hirmos.android.network.drag
import kotlin.math.abs

internal data class DropMarker(val row: String, val after: Boolean)
private data class HeldRows(val ids: Set<String>, val point: Offset)

/** The gesture belongs to the viewport so recycling its original handle at an edge cannot drop it. */
internal class PlaylistDrag(private val page: PlaylistPage, private val scroll: LazyListState,
    private val selected: Set<String>, private val actions: PlaylistActions) {
    private val handles = mutableMapOf<String, LayoutCoordinates>()
    private val entries = page.entries.mapTo(hashSetOf()) { it.id }
    private var viewport: LayoutCoordinates? = null
    private var held by mutableStateOf<HeldRows?>(null)
    val dragging get() = held != null
    private val target by derivedStateOf { held?.let { hit(it.point) } }
    private val marker by derivedStateOf {
        target?.takeIf { page.drag(held?.ids.orEmpty(), it.row, it.after) != null }
    }

    private fun hit(point: Offset): DropMarker? {
        val area = viewport?.takeIf { it.isAttached } ?: return null
        if (point.x !in 0f..area.size.width.toFloat() || point.y !in 0f..area.size.height.toFloat()) return null
        val info = scroll.layoutInfo
        val y = point.y + info.viewportStartOffset
        val line = info.visibleItemsInfo.firstOrNull { it.key in entries && y >= it.offset && y < it.offset + it.size }
            ?: return null
        return DropMarker(line.key as String, y >= line.offset + line.size / 2f)
    }

    fun cancel() { held = null }

    fun Modifier.dragSurface(): Modifier = onGloballyPositioned { viewport = it }.pointerInput(this@PlaylistDrag) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = true, pass = PointerEventPass.Initial)
            val area = viewport?.takeIf { it.isAttached } ?: return@awaitEachGesture
            val id = handles.entries.firstOrNull { (_, handle) ->
                handle.isAttached && area.localBoundingBoxOf(handle).contains(down.position)
            }?.key ?: return@awaitEachGesture
            val ids = if (selected.isEmpty()) setOf(id) else selected.takeIf { id in it } ?: return@awaitEachGesture
            var started = false
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull()?.takeIf { it.id == down.id && !it.isConsumed } ?: break
                    if (started && !dragging) break
                    if (!change.pressed) {
                        if (started) {
                            change.consume()
                            val destination = hit(change.position)
                            cancel()
                            if (destination != null) actions.drop(page, ids, destination.row, destination.after)
                        }
                        break
                    }
                    if (!started) {
                        val delta = change.position - down.position
                        if (abs(delta.x) > viewConfiguration.touchSlop && abs(delta.x) > abs(delta.y)) break
                        if (abs(delta.y) < viewConfiguration.touchSlop) continue
                        started = true
                    }
                    change.consume()
                    held = HeldRows(ids, change.position)
                }
            } finally {
                cancel()
            }
        }
    }

    @Composable
    fun ScrollAtEdges() {
        val density = LocalDensity.current
        LaunchedEffect(this, dragging, density) {
            if (!dragging) return@LaunchedEffect
            val band = with(density) { 48.dp.toPx() }
            var last = withFrameNanos { it }
            while (dragging) {
                val now = withFrameNanos { it }
                val seconds = (now - last).coerceIn(0, 40_000_000) / 1_000_000_000f
                last = now
                val point = held?.point ?: break
                val bounds = viewport?.takeIf { it.isAttached }?.size ?: break
                if (point.x !in 0f..bounds.width.toFloat() || point.y !in 0f..bounds.height.toFloat()) continue
                val margin = minOf(band, bounds.height / 3f)
                val depth = when {
                    point.y < margin -> point.y - margin
                    point.y > bounds.height - margin -> point.y - bounds.height + margin
                    else -> continue
                }
                scroll.scrollBy(depth * 12f * seconds)
            }
        }
    }

    fun Modifier.dropIndicator(id: String) = drawWithContent {
        drawContent()
        val insertion = marker?.takeIf { it.row == id } ?: return@drawWithContent
        val stroke = 3.dp.toPx()
        val y = if (insertion.after) size.height - stroke / 2 else stroke / 2
        drawLine(Amber, Offset(0f, y), Offset(size.width, y), stroke)
    }

    @Composable
    fun Handle(entry: PlaylistEntry) {
        val id = entry.id
        val enabled = selected.isEmpty() || id in selected
        DisposableEffect(this, id) { onDispose { handles.remove(id) } }
        IconButton(enabled = enabled,
            onClick = { actions.show(PlaylistEditor.Arrange(page.summary, selected.ifEmpty { setOf(id) }, true)) },
            modifier = Modifier.size(48.dp).onGloballyPositioned { handles[id] = it }) {
            Icon(PlaylistIcon, "Mover " + if (selected.size > 1 && enabled) "selección" else entry.track.title,
                tint = when {
                    held?.ids?.contains(id) == true -> Amber
                    enabled -> Muted
                    else -> Muted.copy(alpha = 0.35f)
                })
        }
    }
}
