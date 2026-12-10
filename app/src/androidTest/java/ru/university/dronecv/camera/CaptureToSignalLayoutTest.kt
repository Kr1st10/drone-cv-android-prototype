package ru.university.dronecv.camera

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureToSignalLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun digitGrowthKeepsFollowingReadingInPlaceAtDifferentWidthsAndFontScales() {
        var latency by mutableStateOf("99.9 мс")
        var width by mutableStateOf(240.dp)
        var scale by mutableStateOf(1f)
        var signalLabel by mutableStateOf("наблюдение LK")
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) {
                MaterialTheme {
                    Column(Modifier.width(width)) {
                        CaptureToSignalReadout(signalLabel, latency)
                        Text("Следующий показатель", Modifier.testTag("following-reading"))
                    }
                }
            }
        }
        for ((w, fontScale) in listOf(240.dp to 1f, 320.dp to 1.5f)) {
            for (kind in listOf("наблюдение LK", "коррекция LK")) {
                compose.runOnIdle { width = w; scale = fontScale; signalLabel = kind; latency = "99.9 мс" }
                val before = compose.onNodeWithTag("following-reading").fetchSemanticsNode().boundsInRoot.top
                compose.runOnIdle { latency = "100.0 мс" }
                assertEquals(before, compose.onNodeWithTag("following-reading").fetchSemanticsNode().boundsInRoot.top, 0f)
                compose.runOnIdle { latency = "999.9 мс" }
                assertEquals(before, compose.onNodeWithTag("following-reading").fetchSemanticsNode().boundsInRoot.top, 0f)
            }
        }
    }
}
