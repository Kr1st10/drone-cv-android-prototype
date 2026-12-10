package ru.university.dronecv.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveOverlayCrosshairTest {
    @get:Rule val compose = createComposeRule()

    @Test fun crosshairIsCenteredAndVisibleWithoutDetection() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f)) {
                LiveOverlay(LiveState(), false, Modifier.size(200.dp, 120.dp)
                    .background(Color.DarkGray).testTag("overlay"))
            }
        }
        val pixels = compose.onNodeWithTag("overlay").captureToImage().toPixelMap()
        val x = pixels.width / 2
        val y = pixels.height / 2
        for ((dx, dy) in listOf(-16 to 0, 16 to 0, 0 to -16, 0 to 16)) {
            val color = pixels[x + dx, y + dy]
            assertTrue("missing crosshair segment at $dx, $dy", color.red > 0.8f && color.green > 0.8f && color.blue > 0.8f)
        }
        val center = pixels[x, y]
        assertTrue("center gap is covered", center.red < 0.4f && center.red > 0.1f)
    }
}
