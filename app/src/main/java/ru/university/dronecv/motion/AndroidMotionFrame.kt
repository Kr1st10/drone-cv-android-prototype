package ru.university.dronecv.motion

import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import ru.university.dronecv.camera.CameraFrameSnapshot
import ru.university.dronecv.camera.FrameStamp
import ru.university.dronecv.detection.yolo.ArgbImage
import ru.university.dronecv.detection.yolo.Rotation
import ru.university.dronecv.detection.yolo.rotated

/** Called on the vision worker after ImageProxy has been closed. */
fun recordMotionFrame(journal: MotionJournal, frame: CameraFrameSnapshot, token: Long, stamp: FrameStamp): Long? {
    val crop = frame.fullImageCrop?.rotated(frame.image.width, frame.image.height, frame.rotationDegrees)
    val marker = MotionMarkerDecoder.decode(frame.image, frame.rotationDegrees, frame.fullImageCrop)
    val uprightWidth = crop?.width ?: if (frame.rotationDegrees % 180 == 0) frame.image.width else frame.image.height
    val uprightHeight = crop?.height ?: if (frame.rotationDegrees % 180 == 0) frame.image.height else frame.image.width
    val calibration = if (marker != null && journal.needsImage(token)) {
        val upright = if (crop == null) frame.image.rotated(frame.rotationDegrees) else {
            val index = Rotation.of(frame.rotationDegrees).indexer(frame.image.width, frame.image.height)
            val origin = index[0] + crop.left * index[1] + crop.top * index[2]
            val pixels = IntArray(crop.width * crop.height)
            for (y in 0 until crop.height) for (x in 0 until crop.width) {
                pixels[y * crop.width + x] = frame.image.pixels[origin + x * index[1] + y * index[2]]
            }
            ArgbImage(crop.width, crop.height, pixels)
        }
        val bitmap = Bitmap.createBitmap(upright.pixels, upright.width, upright.height, Bitmap.Config.ARGB_8888)
        try {
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output))
            "data:image/jpeg;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } finally { bitmap.recycle() }
    } else null
    val id = journal.frame(token, stamp, uprightWidth, uprightHeight, marker, calibration)
    if (id != null) journal.event(token, "frame_geometry", "{\"frame_id\":\"$id\",\"source_width\":${frame.sourceWidth},\"source_height\":${frame.sourceHeight},\"crop\":[${frame.cropLeft},${frame.cropTop},${frame.cropRight},${frame.cropBottom}],\"rotation_degrees\":${frame.rotationDegrees}}")
    return id
}
