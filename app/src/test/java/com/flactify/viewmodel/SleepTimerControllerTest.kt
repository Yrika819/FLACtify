package com.flactify.viewmodel

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SleepTimerControllerTest {
    @Test
    fun `timer invokes callback after configured duration`() = runTest {
        var callbackCount = 0
        val controller = SleepTimerController(this) { callbackCount++ }

        controller.setSleepTimer(1)
        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(1, callbackCount)
    }

    @Test
    fun `cancel prevents callback`() = runTest {
        var callbackCount = 0
        val controller = SleepTimerController(this) { callbackCount++ }

        controller.setSleepTimer(1)
        controller.cancel()
        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(0, callbackCount)
    }

    @Test
    fun `reported minutes follow the running timer`() = runTest {
        val controller = SleepTimerController(this) {}

        controller.setSleepTimer(1)
        assertEquals(1, controller.minutes.value)
        controller.cancel()
        assertEquals(0, controller.minutes.value)

        controller.setSleepTimer(1)
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(0, controller.minutes.value)
    }

    @Test
    fun `a new length replaces the running timer`() = runTest {
        var callbackCount = 0
        val controller = SleepTimerController(this) { callbackCount++ }

        controller.setSleepTimer(1)
        advanceTimeBy(30_000L)
        controller.setSleepTimer(2)
        advanceTimeBy(119_999L)
        runCurrent()
        assertEquals(0, callbackCount)
        assertEquals(2, controller.minutes.value)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, callbackCount)
    }
}
