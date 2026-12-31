package org.hirmos.android.ui

import org.hirmos.android.downloads.FileState

internal enum class DeviceOrder(val label: String) {
    ORIGINAL("Orden habitual"), TITLE("Título"), ARTIST("Artista"), ALBUM("Álbum"), STATUS("Estado")
}

internal enum class DeviceFilter(val label: String) {
    ALL("Todas"), READY("Completas"), PENDING("Pendientes"), FAILED("Con errores")
}

internal fun DownloadView.orders(): List<DeviceOrder> = when (this) {
    DownloadView.SAVES -> listOf(DeviceOrder.ORIGINAL, DeviceOrder.TITLE, DeviceOrder.STATUS)
    DownloadView.SONGS -> listOf(DeviceOrder.TITLE, DeviceOrder.ARTIST, DeviceOrder.ALBUM)
    DownloadView.ALBUMS -> listOf(DeviceOrder.TITLE, DeviceOrder.ARTIST)
    DownloadView.PLAYLISTS -> listOf(DeviceOrder.ORIGINAL, DeviceOrder.TITLE, DeviceOrder.STATUS)
    DownloadView.ARTISTS -> listOf(DeviceOrder.ARTIST)
}

internal fun DownloadView.filters(): List<DeviceFilter> = when (this) {
    DownloadView.SAVES, DownloadView.PLAYLISTS -> DeviceFilter.entries
    else -> emptyList()
}

private fun LocalRow.status(): DeviceFilter {
    val all = saved?.songs ?: tracks
    return when {
        all.any { it.state == FileState.FAILED } -> DeviceFilter.FAILED
        all.isNotEmpty() && all.all { it.ready } -> DeviceFilter.READY
        else -> DeviceFilter.PENDING
    }
}

internal fun List<LocalRow>.arrange(view: DownloadView, order: DeviceOrder, stage: DeviceFilter): List<LocalRow> {
    val filtered = if (stage !in view.filters() || stage == DeviceFilter.ALL) this else filter { it.status() == stage }
    val effective = order.takeIf { it in view.orders() } ?: view.orders().first()
    if (effective == DeviceOrder.ORIGINAL) return filtered
    // Project a new list. Never reorder the tracks inside a selection or a playing queue.
    val tokens = filtered.associate { row ->
        val title = row.title.searchKey()
        val primary = when (effective) {
            DeviceOrder.ARTIST -> when (view) {
                DownloadView.ARTISTS -> title
                DownloadView.ALBUMS -> row.albumCredit?.subtitle ?: row.image?.artist.orEmpty()
                else -> row.image?.artist.orEmpty()
            }.searchKey()
            DeviceOrder.ALBUM -> row.image?.album.orEmpty().searchKey()
            DeviceOrder.STATUS -> row.status().ordinal.toString()
            else -> title
        }
        row.id to Pair(primary, title)
    }
    return filtered.sortedWith(compareBy({ tokens.getValue(it.id).first }, { tokens.getValue(it.id).second }, { it.id }))
}
