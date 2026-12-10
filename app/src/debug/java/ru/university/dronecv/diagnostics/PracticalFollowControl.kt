package ru.university.dronecv.diagnostics

import ru.university.dronecv.follow.FollowProfile

/** Session-only response; the measured profile and its limits are left untouched. */
internal fun effectivePracticalFollowControl(profile: FollowProfile, fasterResponse: Boolean): FollowProfile =
    profile.copy(lambda = if (fasterResponse) 1.0 else 0.5)
