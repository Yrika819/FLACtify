package com.flactify.viewmodel

import com.flactify.SleepTimer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The timer must outlive the screen that set it, because playback does. */
@OptIn(ExperimentalCoroutinesApi::class)
class SleepTimerLifetimeTest {
    private val dispatcher = StandardTestDispatcher()
    private var pauses = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        SleepTimer.attach { pauses++ }
    }

    @After
    fun tearDown() {
        SleepTimer.detach()
        Dispatchers.resetMain()
    }

    @Test
    fun `playback still stops after the screen was discarded`() = runTest(dispatcher) {
        discardScreenAfterSetting(15)

        advanceTimeBy(15 * MINUTE_MS - 1L)
        runCurrent()
        assertEquals(0, pauses)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, pauses)
    }

    @Test
    fun `a reopened screen shows the running timer until it ends`() = runTest(dispatcher) {
        discardScreenAfterSetting(30)

        val reopened = PlayerViewModel()
        assertEquals(30, reopened.sleepTimerMinutes.value)

        advanceTimeBy(30 * MINUTE_MS)
        runCurrent()
        assertEquals(0, reopened.sleepTimerMinutes.value)
    }

    @Test
    fun `a reopened screen can cancel the running timer`() = runTest(dispatcher) {
        discardScreenAfterSetting(15)

        val reopened = PlayerViewModel()
        reopened.cancelSleepTimer()
        assertEquals(0, reopened.sleepTimerMinutes.value)

        advanceTimeBy(60 * MINUTE_MS)
        runCurrent()
        assertEquals(0, pauses)
    }

    @Test
    fun `a reopened screen can change the running timer`() = runTest(dispatcher) {
        discardScreenAfterSetting(15)
        advanceTimeBy(10 * MINUTE_MS)

        val reopened = PlayerViewModel()
        reopened.setSleepTimer(30)
        assertEquals(30, reopened.sleepTimerMinutes.value)

        advanceTimeBy(30 * MINUTE_MS - 1L)
        runCurrent()
        assertEquals(0, pauses)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, pauses)
    }

    @Test
    fun `the timer ends with the playback service`() = runTest(dispatcher) {
        val viewModel = PlayerViewModel()
        viewModel.setSleepTimer(15)

        SleepTimer.detach()
        assertEquals(0, viewModel.sleepTimerMinutes.value)

        SleepTimer.attach { pauses++ }
        advanceTimeBy(60 * MINUTE_MS)
        runCurrent()
        assertEquals(0, pauses)
    }

    private fun discardScreenAfterSetting(minutes: Int) {
        val viewModel = PlayerViewModel()
        viewModel.setSleepTimer(minutes)
        viewModel.cleanup()
    }

    private companion object {
        const val MINUTE_MS = 60_000L
    }
}
