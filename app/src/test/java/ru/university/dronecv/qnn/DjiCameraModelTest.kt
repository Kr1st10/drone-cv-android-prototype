package ru.university.dronecv.qnn

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import ru.university.dronecv.detection.onnx.YoloEngineOptions
import ru.university.dronecv.detection.onnx.YoloOnnxEngine
import ru.university.dronecv.detection.yolo.ArgbImage

class DjiCameraModelTest {
    @Test fun exactPortraitModelRunsWithUnpaddedInput() {
        val path = System.getProperty("drone.1152.model.path")
        assumeNotNull(path)
        YoloOnnxEngine.fromFile(File(checkNotNull(path)), YoloEngineOptions(nativePortraitInput = true)).use { engine ->
            assertArrayEquals(longArrayOf(1, 3, 1536, 1152), engine.spec.inputShape)
            assertArrayEquals(longArrayOf(1, 5, 36288), engine.spec.outputShape)
            assertEquals(listOf("drone"), engine.spec.labels)
            val source = ArgbImage(1920, 1440, IntArray(1920 * 1440) { 0xff808080.toInt() })
            val resized = FullFrame1152Resize().resize(source, 90)
            val output = engine.detect(resized)
            assertEquals(1152, output.imageWidth)
            assertEquals(1536, output.imageHeight)
            assertEquals(0, output.letterbox.padLeft)
            assertEquals(0, output.letterbox.padTop)
            assertTrue(output.inferenceMs > 0)
        }
    }
}
