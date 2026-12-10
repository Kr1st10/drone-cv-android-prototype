package ru.university.dronecv.diagnostics

import androidx.compose.runtime.Composable
import ru.university.dronecv.camera.LiveController

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun PhysicalCenteringControls(controller: LiveController<*>, yoloReady: Boolean) = Unit

@Composable
internal fun PhysicalSafetyAction(fallback: @Composable () -> Unit) = fallback()

@Composable
internal fun PhysicalCenteringReadings() = Unit
