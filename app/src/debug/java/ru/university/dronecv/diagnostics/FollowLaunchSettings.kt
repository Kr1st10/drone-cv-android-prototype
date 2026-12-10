package ru.university.dronecv.diagnostics

import java.util.concurrent.Executor

internal data class FollowLaunchChoices(
    val confirmed: Boolean = false,
    val noFixedDuration: Boolean = false,
    val noAngleLimits: Boolean = false,
    val fasterResponse: Boolean = false,
) {
    fun encode(): Int = (if (confirmed) 1 else 0) or (if (noFixedDuration) 2 else 0) or
        (if (noAngleLimits) 4 else 0) or (if (fasterResponse) 8 else 0)

    companion object {
        fun decode(value: Any?): FollowLaunchChoices {
            if (value !is Int || value !in 0..15) return FollowLaunchChoices()
            return FollowLaunchChoices(value and 1 != 0, value and 2 != 0, value and 4 != 0, value and 8 != 0)
        }
    }
}

internal data class FollowLaunchSettingsState(
    val profileId: String? = null,
    val loaded: Boolean = false,
    val choices: FollowLaunchChoices = FollowLaunchChoices(),
    val saveFailed: Boolean = false,
)

/** All public methods and callbacks run on the UI thread; IO is serialized by the supplied executor. */
internal class FollowLaunchSettings(
    private val io: Executor,
    private val ui: Executor,
    private val read: (String) -> Any?,
    private val write: (String, Int) -> Boolean,
    private val publish: (FollowLaunchSettingsState) -> Unit,
) {
    var state = FollowLaunchSettingsState()
        private set
    private var revision = 0L

    fun select(profileId: String?) {
        if (state.profileId == profileId) return
        val token = ++revision
        update(FollowLaunchSettingsState(profileId = profileId))
        if (profileId == null) return
        io.execute {
            val result = runCatching { FollowLaunchChoices.decode(read(profileId)) }
            ui.execute {
                if (revision == token && state.profileId == profileId) {
                    update(state.copy(loaded = true, choices = result.getOrDefault(FollowLaunchChoices())))
                }
            }
        }
    }

    fun edit(profileId: String?, transform: (FollowLaunchChoices) -> FollowLaunchChoices) {
        if (!state.loaded || profileId == null || state.profileId != profileId) return
        val choices = transform(state.choices)
        val token = ++revision
        update(state.copy(choices = choices, saveFailed = false))
        io.execute {
            val saved = runCatching { write(profileId, choices.encode()) }.getOrDefault(false)
            ui.execute {
                if (revision == token && state.profileId == profileId) update(state.copy(saveFailed = !saved))
            }
        }
    }

    private fun update(value: FollowLaunchSettingsState) {
        state = value
        publish(value)
    }
}
