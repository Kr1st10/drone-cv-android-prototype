package ru.university.dronecv.camera

import ru.university.dronecv.tracking.FrameKey

internal enum class YoloAnalysisKind { SUCCESS, ERROR, DISCARDED }

internal data class YoloAnalysisOutcome(
    val key: FrameKey,
    val stamp: FrameStamp,
    val completedNs: Long,
    val kind: YoloAnalysisKind,
    val hasDrone: Boolean = false,
)
