package ru.university.dronecv.diagnostics

import ru.university.dronecv.follow.FollowProfile

/** Session-only response; the measured speed limit and stored profile remain unchanged. */
internal fun effectivePracticalFollowControl(profile: FollowProfile, fasterResponse: Boolean): FollowProfile =
    profile.copy(
        lambda = if (fasterResponse) 1.5 else 0.75,
        maxAcceleration = if (profile.maxAcceleration > Double.MAX_VALUE / 2) Double.MAX_VALUE
            else profile.maxAcceleration * 2,
    )
