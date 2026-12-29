package com.flactify.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Work that outlives its test must not fail the next one. See BackgroundMainDispatcherFactory. */
@OptIn(ExperimentalCoroutinesApi::class)
class LateMainDispatchTest {
    @Test
    fun `background work returning to Main after resetMain does not break the next test`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            object : ViewModel() {}.viewModelScope.launch {
                withContext(Dispatchers.IO) {
                    entered.countDown()
                    release.await()
                }
                returned.countDown()
            }
            assertTrue(entered.await(30, TimeUnit.SECONDS))
        } finally {
            Dispatchers.resetMain()
        }
        release.countDown()

        assertTrue("the work never got back to Main", returned.await(10, TimeUnit.SECONDS))
        // Throws UncaughtExceptionsBeforeTest if the leftover work failed.
        runTest { }
    }
}
