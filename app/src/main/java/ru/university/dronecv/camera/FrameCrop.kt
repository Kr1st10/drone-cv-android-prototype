package ru.university.dronecv.camera

internal data class FrameCrop(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top

    fun rotated(width: Int, height: Int, degrees: Int): FrameCrop = when (degrees) {
        0 -> this
        90 -> FrameCrop(height - bottom, left, height - top, right)
        180 -> FrameCrop(width - right, height - bottom, width - left, height - top)
        270 -> FrameCrop(top, width - right, bottom, width - left)
        else -> error("Unsupported rotation: $degrees")
    }
}
