package ru.university.dronecv.qnn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import ru.university.dronecv.detection.yolo.ArgbImage
import java.io.File

class FullFrame1152ResizeTest {
    @Test fun liveResizerMatchesAllEightOfflineInputsPixelForPixel() {
        val path = System.getProperty("drone.1152.fixture.path")
        assumeNotNull(path)
        val directory = File(checkNotNull(path))
        val resizer = FullFrame1152Resize()
        val expectedFiles = directory.listFiles { file -> file.name.endsWith("-1152x1536.png") }.orEmpty()
        assertEquals(8, expectedFiles.size)
        expectedFiles.forEach { fixture ->
            val original = readTestPng(directory.resolve(fixture.name.replace("-1152x1536", "")))
            val rotation = if (original.width == 1920) 90 else 0
            val expected = readTestPng(fixture)
            val actual = resizer.resize(original, rotation)
            assertEquals(expected.width, actual.width)
            assertEquals(expected.height, actual.height)
            assertTrue(fixture.name, expected.pixels.contentEquals(actual.pixels))
        }
    }

    @Test fun rotatingNinetyOrTwoHundredSeventyProducesTheSameUprightInput() {
        val width = 1920
        val height = 1440
        val image = ArgbImage(width, height, IntArray(width * height) { 0xff000000.toInt() or (it * 2917 and 0xffffff) })
        val reversed = ArgbImage(width, height, image.pixels.reversedArray())
        val resizer = FullFrame1152Resize()
        val clockwise = resizer.resize(image, 90).pixels.copyOf()
        assertTrue(clockwise.contentEquals(resizer.resize(reversed, 270).pixels))
    }

}

internal fun readTestPng(file: File): ArgbImage {
    // The Android compiler exposes Android APIs, while this test runs on a desktop JDK.
    val decoder = Class.forName("javax.imageio.ImageIO").getMethod("read", File::class.java)
    val image = checkNotNull(decoder.invoke(null, file))
    val type = image.javaClass
    val width = type.getMethod("getWidth").invoke(image) as Int
    val height = type.getMethod("getHeight").invoke(image) as Int
    val integer = Int::class.javaPrimitiveType
    val getRgb = type.getMethod("getRGB", integer, integer, integer, integer, IntArray::class.java, integer, integer)
    val rgb = getRgb.invoke(image, 0, 0, width, height, null, 0, width) as IntArray
    return ArgbImage(width, height, rgb)
}
