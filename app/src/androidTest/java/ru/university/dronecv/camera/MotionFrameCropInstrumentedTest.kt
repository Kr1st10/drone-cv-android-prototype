package ru.university.dronecv.camera

import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.university.dronecv.detection.onnx.YoloResult
import ru.university.dronecv.detection.yolo.ArgbImage
import ru.university.dronecv.detection.yolo.Letterbox
import ru.university.dronecv.detection.yolo.PixelBox
import ru.university.dronecv.detection.yolo.YoloDetection
import ru.university.dronecv.detection.yolo.rotated
import ru.university.dronecv.motion.MotionJournal
import ru.university.dronecv.motion.recordMotionFrame
import ru.university.dronecv.tracking.FrameKey
import ru.university.dronecv.tracking.GrayFrame

@RunWith(AndroidJUnit4::class)
class MotionFrameCropInstrumentedTest {
    @Test fun journalImageMarkerAndDetectionSharePreviewCropForEveryRotation() {
        val upright = imageWithMarker()
        val uprightCrop = FrameCrop(30, 25, 210, 175)
        for (retainedFull in listOf(true, false)) for (rotation in listOf(0, 90, 180, 270)) {
            val input = if (retainedFull) upright else ArgbImage(180, 150, IntArray(180 * 150) { i ->
                upright[30 + i % 180, 25 + i / 180]
            })
            val raw = input.rotated((360 - rotation) % 360)
            val rawCrop = if (retainedFull) uprightCrop.rotated(upright.width, upright.height, (360 - rotation) % 360)
                else FrameCrop(0, 0, raw.width, raw.height)
            val pool = CameraFramePool()
            val lease = checkNotNull(pool.acquire(raw.width, raw.height))
            raw.pixels.copyInto(lease.pixels)
            val frame = CameraFrameSnapshot(ArgbImage(raw.width, raw.height, lease.pixels), rotation, 0.0, lease,
                raw.width, raw.height, rawCrop.left, rawCrop.top, rawCrop.right, rawCrop.bottom, retainedFull)
            try {
                val stamp = FrameStamp(null, CaptureTimebase.UNKNOWN, 2_000_000_000L)
                val journal = MotionJournal({ 1_000_000_000L })
                journal.start()
                val token = checkNotNull(journal.token())
                val id = checkNotNull(recordMotionFrame(journal, frame, token, stamp))
                val box = if (retainedFull) PixelBox(160f, 115f, 180f, 135f) else PixelBox(130f, 90f, 150f, 110f)
                val inference = YoloResult(input.width, input.height, listOf(YoloDetection(0, "drone", 0.9f, box)),
                    Letterbox.compute(input.width, input.height, 640), 0.0, 0.0, 0.0).toLiveInference(frame, 640)
                journal.detection(token, id, inference.detections.single(), stamp.analyzerEntryNs)
                val gray = GrayFrame.fromArgb(FrameKey(1, 1, 1), stamp, frame.image, rotation, frame.fullImageCrop)
                assertEquals(180, gray.cropWidth); assertEquals(150, gray.cropHeight)
                journal.stop()
                val report = JSONObject(checkNotNull(journal.ui.value.report))
                val geometry = report.getJSONObject("geometry")
                assertEquals(180, geometry.getInt("width")); assertEquals(150, geometry.getInt("height"))
                assertEquals("89abcdef", report.getJSONArray("frames").getJSONObject(0).getJSONObject("marker").getString("run_id"))
                val calibration = report.getJSONObject("calibration_image")
                val bytes = Base64.decode(calibration.getString("data_url").substringAfter(','), Base64.DEFAULT)
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                try {
                    assertEquals(180, bitmap.width); assertEquals(150, bitmap.height)
                    val bbox = report.getJSONArray("detections").getJSONObject(0).getJSONArray("bbox")
                    assertEquals(130.0, bbox.getDouble(0) * bitmap.width, 0.001)
                    assertEquals(90.0, bbox.getDouble(1) * bitmap.height, 0.001)
                    val color = bitmap.getPixel(140, 100)
                    assertTrue("JPEG and bbox point to different content", Color.red(color) > 180 && Color.green(color) < 80)
                } finally { bitmap.recycle() }
            } finally { frame.close() }
        }
    }

    private fun imageWithMarker(): ArgbImage {
        val width = 1300; val height = 900
        val pixels = IntArray(width * height) { Color.BLACK }
        val data = intArrayOf(0xd1, 0x89, 0xab, 0xcd, 0xef, 0xfe, 0xdc, 0xba, 0x98, 0)
        var crc = 0
        for (i in 0..8) {
            crc = crc xor data[i]
            repeat(8) { crc = if (crc and 128 != 0) ((crc shl 1) xor 7) and 255 else (crc shl 1) and 255 }
        }
        data[9] = crc
        for (y in 0 until 60) for (x in 0 until 72) {
            val row = y / 6; val col = x / 6; val bit = (row - 1) * 10 + col - 1
            val black = row in 1..8 && col in 1..10 && data[bit / 8] and (1 shl (7 - bit % 8)) != 0
            pixels[(45 + y) * width + 55 + x] = if (black) Color.BLACK else Color.WHITE
        }
        for (y in 115 until 135) for (x in 160 until 180) pixels[y * width + x] = Color.RED
        return ArgbImage(width, height, pixels)
    }
}
