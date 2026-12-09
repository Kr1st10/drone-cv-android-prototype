package ru.university.dronecv.camera

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import ru.university.dronecv.BuildConfig

/** UI-thread state. A new selection rebinds Preview and Analysis as one viewport. */
internal class CameraProbeState {
    var selectionEpoch by mutableStateOf(0L)
    var requestedZoom by mutableFloatStateOf(if (BuildConfig.QNN_DJI_CAMERA) 5f else 1f)
    var physicalId by mutableStateOf<String?>(null)
    var logicalId by mutableStateOf<String?>(null)
    var activePhysicalId by mutableStateOf<String?>(null)
    var physicalIds by mutableStateOf<List<String>>(emptyList())
    var zoomRange by mutableStateOf<ZoomRange?>(null)
    var actualZoom by mutableStateOf<Float?>(null)
    // Camera2 result metadata, separate from CameraX ZoomState; never optical-lens evidence.
    var captureZoom by mutableStateOf<Float?>(null)
    var captureFpsRange by mutableStateOf<List<Int>?>(null)
    var requestedAf: Int? by mutableStateOf(null)
    var requestedAe: Int? by mutableStateOf(null)
    var requestedStabilization: Int? by mutableStateOf(null)
    var actualAf: Int? by mutableStateOf(null)
    var actualAe: Int? by mutableStateOf(null)
    var actualStabilization: Int? by mutableStateOf(null)
    var availableAf: List<Int>? by mutableStateOf(null)
    var availableAe: List<Int>? by mutableStateOf(null)
    var availableStabilization: List<Int>? by mutableStateOf(null)
    var loading by mutableStateOf(false)
    var warning by mutableStateOf<String?>(null)

    companion object {
        val Saver = listSaver<CameraProbeState, Any>(
            save = { listOf(it.requestedZoom, it.physicalId ?: "") },
            restore = { saved -> CameraProbeState().apply {
                requestedZoom = saved[0] as Float
                physicalId = (saved[1] as String).ifEmpty { null }
            } },
        )
    }
}

@Composable
internal fun rememberCameraProbeState(): CameraProbeState =
    rememberSaveable(saver = CameraProbeState.Saver) { CameraProbeState() }
