package com.flactify

import com.flactify.viewmodel.SleepTimerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

/**
 * The sleep timer for the current playback. Main thread only.
 *
 * It belongs to [PlaybackService], not to a screen: Android can discard the screen while music keeps
 * playing, and the timer must still stop it. A new screen reads the running timer from [minutes].
 */
internal object SleepTimer {
    private var onFinished: (() -> Unit)? = null

    private val controller = SleepTimerController(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
        onTimerFinished = { onFinished?.invoke() }
    )

    /** The length chosen for the running timer, or 0 when none is running. */
    val minutes: StateFlow<Int> = controller.minutes

    fun set(minutes: Int) = controller.setSleepTimer(minutes)

    fun cancel() = controller.cancel()

    /** Called by the service that owns the player, which [onFinished] must pause. */
    fun attach(onFinished: () -> Unit) {
        this.onFinished = onFinished
    }

    /** The service is gone and playback with it, so a running timer has nothing left to stop. */
    fun detach() {
        cancel()
        onFinished = null
    }
}
