package org.hirmos.android

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.hirmos.android.network.LibrarySection
import org.hirmos.android.network.LibraryStats
import org.hirmos.android.network.OnlineState
import org.hirmos.android.ui.HirmosTheme
import org.hirmos.android.ui.LibraryTabs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class LibraryTabsTest {
    private val labels = listOf("Álbumes", "Artistas", "Canciones", "Géneros")

    @Test fun offlineGenresKeepsTheLabelAndCountRowsAligned() = checkRows(1f, 4)
    @Test fun offlineGenresAlsoAlignsWhenLargeTypeSplitsTheTabs() = checkRows(1.5f, 2)

    private fun checkRows(scale: Float, columns: Int) {
        val automation = DeviceTest.instrumentation.uiAutomation
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val repository = (activity.application as HirmosApplication).online
                activity.setContent {
                    HirmosTheme {
                        val density = LocalDensity.current.density
                        CompositionLocalProvider(LocalDensity provides Density(density, scale)) {
                            Surface {
                                Column(Modifier.safeDrawingPadding().width(320.dp)) {
                                    LibraryTabs(OnlineState(section = LibrarySection.GENRES),
                                        LibraryStats(2, 3, 14, 0), true, repository, device = true)
                                }
                            }
                        }
                    }
                }
            }
            val bounds = mutableMapOf<String, Rect>()
            fun capture(node: AccessibilityNodeInfo) {
                val label = (node.text ?: node.contentDescription)?.toString()
                if (!label.isNullOrBlank()) bounds[label] = Rect().also(node::getBoundsInScreen)
                for (i in 0 until node.childCount) node.getChild(i)?.let(::capture)
            }
            DeviceTest.await("Missing library tabs or offline availability label") {
                bounds.clear()
                automation.rootInActiveWindow?.let(::capture)
                (labels + listOf("2", "3", "14", "Solo en línea")).all { it in bounds }
            }
            assertFalse("An unavailable genre count must not appear as zero", "0" in bounds)
            val rows = labels.chunked(columns)
            for (row in rows) {
                val top = bounds.getValue(row.first()).top
                for (label in row) assertEquals(bounds.toString(), top, bounds.getValue(label).top)
            }
            assertEquals(bounds.toString(), rows.size, labels.map { bounds.getValue(it).top }.distinct().size)
            assertEquals(bounds.toString(), bounds.getValue("14").top, bounds.getValue("Solo en línea").top)
        }
    }
}
