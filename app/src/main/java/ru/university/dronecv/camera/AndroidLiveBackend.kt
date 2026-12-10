package ru.university.dronecv.camera

import android.content.Context
import android.util.Log
import ru.university.dronecv.detection.onnx.OnnxDroneDetector
import ru.university.dronecv.detection.onnx.YoloEngineOptions
import ru.university.dronecv.detection.onnx.YoloResult
import ru.university.dronecv.detection.onnx.ThreadSessionManager
import ru.university.dronecv.detection.yolo.PixelBox
import ru.university.dronecv.detection.yolo.PostprocessConfig
import ru.university.dronecv.detection.yolo.toDetection

class AndroidLiveBackend(context: Context, initialThreads: Int = 2) : LiveBackend<CameraFrameSnapshot> {
    private val app = context.applicationContext
    private val sessions = ThreadSessionManager(initialThreads) { threads ->
        OnnxDroneDetector.create(app, YoloEngineOptions(intraOpThreads = threads))
    }

    override fun infer(frame: CameraFrameSnapshot, confidence: Float): LiveInference {
        try {
            val active = sessions.session()
            val result = active.detectArgbDetailed(frame.image, frame.rotationDegrees,
                PostprocessConfig(confidenceThreshold = confidence))
            return result.toLiveInference(frame, active.inputSize)
        } catch (e: Exception) {
            Log.e("LiveDetection", "Frame inference failed", e)
            throw e
        }
    }

    override fun changeThreads(threads: Int) = sessions.switchTo(threads)

    override fun close() {
        try { sessions.close() } catch (e: Exception) { Log.e("LiveDetection", "Model release failed", e) }
    }
}

internal fun YoloResult.toLiveInference(frame: CameraFrameSnapshot, inputSize: Int): LiveInference {
    // Full-frame YOLO and the cropped LK/Preview use different pixel origins.
    val view = frame.fullImageCrop?.rotated(frame.image.width, frame.image.height, frame.rotationDegrees)
    val width = view?.width ?: imageWidth
    val height = view?.height ?: imageHeight
    val mapped = detections.map { detection ->
        val box = detection.box
        val local = if (view == null) detection else detection.copy(
            box = PixelBox(box.left - view.left, box.top - view.top, box.right - view.left, box.bottom - view.top))
        local.toDetection(width, height)
    }
    return LiveInference(mapped, width, height, inferenceMs, frame.conversionMs,
        preprocessMs, postprocessMs, inputSize)
}
