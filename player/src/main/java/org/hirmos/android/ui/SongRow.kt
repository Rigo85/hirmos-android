package org.hirmos.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val CatalogItemSpacing = 12.dp
internal val PlaylistItemSpacing = 8.dp

/** Center the rule in the existing list gap, including when the album needs three lines. */
@Composable
internal fun SongDivider(spacing: Dp) {
    HorizontalDivider(Modifier.offset(y = spacing / 2), color = Line)
}

/**
 * Each context owns the title and play actions. Credits are distinct siblings so that
 * opening a record never selects a queue entry or starts a stream. Align the text on
 * either side of the boundary between the title and credit touch targets.
 */
@Composable
internal fun SongRow(
    title: String, duration: String?, highlighted: Boolean, modifier: Modifier = Modifier,
    titleAction: Modifier, position: Int? = null, total: Int = 0, ranked: Boolean = false,
    currentEntry: Boolean = false, leadingAction: Modifier = Modifier,
    leading: @Composable () -> Unit,
    credits: @Composable () -> Unit,
    trailing: @Composable () -> Unit = {},
    details: @Composable () -> Unit = {},
) {
    // A long track can still fit below its cover. Use the actual type size on this device.
    val timeStyle = LocalTextStyle.current.copy(fontSize = 12.sp, lineHeight = 17.sp, fontFeatureSettings = "tnum")
    val underCover = duration != null && rememberTextMeasurer(cacheSize = 1)
        .measure(duration, timeStyle, softWrap = false).size.width <= with(LocalDensity.current) { 48.dp.roundToPx() }
    Row(modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
        if (position != null) TrackNumber(position, total, ranked, highlighted)
        Column(leadingAction, horizontalAlignment = Alignment.CenterHorizontally) {
            leading()
            if (duration != null && underCover) Text(duration, color = Muted, style = timeStyle, softWrap = false)
        }
        Column(Modifier.weight(1f).padding(start = 8.dp, end = 4.dp)) {
            // The label and title form one target. Links to the album and artist stay outside it.
            Column(Modifier.fillMaxWidth().then(titleAction).heightIn(min = 48.dp)
                .wrapContentHeight(Alignment.Bottom).padding(bottom = 3.dp)) {
                if (currentEntry) {
                    Spacer(Modifier.height(4.dp))
                    Eyebrow("ACTUAL")
                }
                Text(title, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(), fontSize = 15.sp, lineHeight = 20.sp,
                    color = if (highlighted) Amber else TextColor)
            }
            credits()
            if (duration != null && !underCover) Text(duration, color = Muted, style = timeStyle)
            details()
        }
        trailing()
    }
}

/** The status belongs to the same 48 dp action as the title. The two links start below it. */
@Composable
internal fun MiniSongTitle(title: String, modifier: Modifier = Modifier, status: String? = null, wrap: Boolean = false) {
    Column(modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalArrangement = Arrangement.Bottom) {
        if (status != null) Text(status, color = Muted, fontSize = 11.sp, lineHeight = 16.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(title, fontWeight = FontWeight.SemiBold, maxLines = if (wrap) 2 else 1, overflow = TextOverflow.Ellipsis,
            fontSize = 15.sp, lineHeight = 20.sp)
    }
}
