package org.hirmos.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import org.hirmos.android.R

// Hirmos palette; do not inherit the device's dynamic Material colors.
internal val Amber = Color(0xffdfa34c)
internal val Muted = Color(0xff9ba1ad)
internal val Background = Color(0xff090b10)
internal val SurfaceColor = Color(0xff101319)
internal val SurfaceRaised = Color(0xff171b22)
internal val TextColor = Color(0xfff3f0e9)
internal val Line = Color.White.copy(alpha = .09f)

@Composable
internal fun HirmosTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(
        primary = Amber, onPrimary = Background, primaryContainer = Color(0xff302719),
        secondary = Amber, onSecondary = Background,
        background = Background, onBackground = TextColor,
        surface = SurfaceColor, onSurface = TextColor, onSurfaceVariant = Muted,
        surfaceVariant = SurfaceRaised, surfaceContainer = SurfaceRaised,
        outline = Muted, outlineVariant = Line, error = Color(0xffe77878),
    ), content = content)
}

@Composable
internal fun Eyebrow(text: String, maxLines: Int = 1) {
    Text(text, color = Amber, fontSize = 10.sp, letterSpacing = 1.5.sp, lineHeight = 15.sp, fontWeight = FontWeight.Bold,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

/** Brand placeholder when the cover is unavailable. */
@Composable
internal fun AlbumArtwork(modifier: Modifier = Modifier) {
    Box(modifier.clip(RoundedCornerShape(12.dp)).background(Brush.linearGradient(
        listOf(Color(0xff44331e), Color(0xff1c1a18), Color(0xff101319)))),
        contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val radius = size.minDimension * .38f
            for (scale in listOf(.68f, .83f, 1f))
                drawCircle(Amber.copy(alpha = .09f), radius * scale, style = Stroke(size.minDimension * .004f))
            drawLine(Amber.copy(alpha = .18f), Offset(size.width * .12f, size.height * .88f),
                Offset(size.width * .88f, size.height * .88f), size.minDimension * .004f)
        }
        Icon(painterResource(R.drawable.hirmos_mark), contentDescription = null,
            tint = Amber, modifier = Modifier.fillMaxSize(.42f))
    }
}

private val heartShape: PathBuilder.() -> Unit = {
    moveTo(12f, 20.6f)
    curveTo(9.2f, 18f, 2.3f, 13.5f, 2.3f, 8.5f)
    curveTo(2.3f, 3.3f, 8.7f, 1.4f, 12f, 5.9f)
    curveTo(15.3f, 1.4f, 21.7f, 3.3f, 21.7f, 8.5f)
    curveTo(21.7f, 13.5f, 14.8f, 18f, 12f, 20.6f)
    close()
}
internal val HeartIcon = outline("Heart", heartShape)
internal val FavoriteIcon = solid("Favorite", heartShape)
internal val PlayIcon = solid("Play") { moveTo(8f, 5f); lineTo(19f, 12f); lineTo(8f, 19f); close() }
internal val PauseIcon = solid("Pause") {
    moveTo(6f, 5f); lineTo(10f, 5f); lineTo(10f, 19f); lineTo(6f, 19f); close()
    moveTo(14f, 5f); lineTo(18f, 5f); lineTo(18f, 19f); lineTo(14f, 19f); close()
}
internal val NextIcon = solid("Next") {
    moveTo(6f, 5f); lineTo(16f, 12f); lineTo(6f, 19f); close()
    moveTo(17f, 5f); lineTo(19f, 5f); lineTo(19f, 19f); lineTo(17f, 19f); close()
}
internal val PreviousIcon = solid("Previous") {
    moveTo(18f, 5f); lineTo(8f, 12f); lineTo(18f, 19f); close()
    moveTo(5f, 5f); lineTo(7f, 5f); lineTo(7f, 19f); lineTo(5f, 19f); close()
}
internal val RepeatIcon = outline("Repeat") {
    moveTo(17f, 2f); lineTo(21f, 6f); lineTo(17f, 10f)
    moveTo(3f, 11f); lineTo(3f, 8f); quadTo(3f, 6f, 5f, 6f); lineTo(21f, 6f)
    moveTo(7f, 14f); lineTo(3f, 18f); lineTo(7f, 22f)
    moveTo(21f, 13f); lineTo(21f, 16f); quadTo(21f, 18f, 19f, 18f); lineTo(3f, 18f)
}
internal val QueueIcon = outline("Queue") {
    moveTo(4f, 6f); lineTo(20f, 6f); moveTo(4f, 11f); lineTo(16f, 11f)
    moveTo(4f, 16f); lineTo(12f, 16f)
    moveTo(17f, 15f); lineTo(21f, 18f); lineTo(17f, 21f); close()
}
internal val DownIcon = outline("Collapse") { moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f) }
internal val CloseIcon = outline("Close") { moveTo(6f, 6f); lineTo(18f, 18f); moveTo(18f, 6f); lineTo(6f, 18f) }
internal val MoreIcon = solid("More") {
    for (y in listOf(5f, 12f, 19f)) {
        moveTo(10.5f, y); arcToRelative(1.5f, 1.5f, 0f, true, true, 3f, 0f)
        arcToRelative(1.5f, 1.5f, 0f, true, true, -3f, 0f); close()
    }
}
private fun solid(name: String, drawing: PathBuilder.() -> Unit) =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.White), pathBuilder = drawing)
    }.build()
internal fun outline(name: String, drawing: PathBuilder.() -> Unit) =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = null, stroke = SolidColor(Color.White), strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = drawing)
    }.build()
