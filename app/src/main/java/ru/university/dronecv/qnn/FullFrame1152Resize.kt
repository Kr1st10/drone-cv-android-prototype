package ru.university.dronecv.qnn

import ru.university.dronecv.detection.yolo.ArgbImage
import ru.university.dronecv.detection.yolo.Rotation

/**
 * Full-frame 4/5 bilinear resize. The Mac reference rounds the vertical RGB interpolation
 * to eight bits before interpolating horizontally. Offsets are pixel-centered: 1, 3, 5, 7 eighths.
 * The output is borrowed until the next call on the detector worker.
 */
internal class FullFrame1152Resize {
    private val output = ArgbImage(1152, 1536, IntArray(1152 * 1536))

    fun resize(image: ArgbImage, rotationDegrees: Int): ArgbImage {
        val rotation = Rotation.of(rotationDegrees)
        require(rotation.rotatedWidth(image.width, image.height) == 1440 &&
            rotation.rotatedHeight(image.width, image.height) == 1920) {
            "Ожидался полный кадр 1440×1920 после поворота"
        }
        val (origin, stepX, stepY) = rotation.indexer(image.width, image.height)
        val source = image.pixels
        val destination = output.pixels
        val column = IntArray(output.width) { (it + it / 4) * stepX }
        for (y in 0 until output.height) {
            val upper = origin + (y + y / 4) * stepY
            val lower = upper + stepY
            val verticalWeight = 2 * (y % 4) + 1
            val row = y * output.width
            for (x in 0 until output.width) {
                val offset = column[x]
                val left = blend(source[upper + offset], source[lower + offset], verticalWeight)
                val right = blend(source[upper + offset + stepX], source[lower + offset + stepX], verticalWeight)
                val horizontalWeight = 2 * (x % 4) + 1
                destination[row + x] = blend(left, right, horizontalWeight) or (0xff shl 24)
            }
        }
        return output
    }

    private fun blend(first: Int, second: Int, weight: Int): Int {
        // Leave eight bits between red and blue so carries from an eight-fold sum stay local.
        val redBlueMask = 0x00ff00ff
        val greenMask = 0x0000ff00
        val complement = 8 - weight
        val rb = ((first and redBlueMask) * complement + (second and redBlueMask) * weight + 0x00040004) ushr 3
        val green = ((first and greenMask) * complement + (second and greenMask) * weight + 0x00000400) ushr 3
        return (rb and redBlueMask) or (green and greenMask)
    }
}
