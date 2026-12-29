package com.flactify.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SleepTimerController(
    private val scope: CoroutineScope,
    private val onTimerFinished: () -> Unit
) {
    private var timerJob: Job? = null

    private val _minutes = MutableStateFlow(0)
    /** The length of the running timer, or 0 when none is running. */
    val minutes: StateFlow<Int> = _minutes.asStateFlow()

    fun setSleepTimer(minutes: Int) {
        cancel()
        if (minutes > 0) {
            _minutes.value = minutes
            timerJob = scope.launch {
                delay(minutes * 60_000L)
                timerJob = null
                _minutes.value = 0
                onTimerFinished()
            }
        }
    }

    fun cancel() {
        timerJob?.cancel()
        timerJob = null
        _minutes.value = 0
    }
}
