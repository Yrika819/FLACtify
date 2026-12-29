package com.flactify.testing

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.internal.MainDispatcherFactory
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext

/**
 * What `Dispatchers.Main` is in JVM tests whenever a test has not set its own.
 *
 * An app always has a main thread, but the mocked Android runtime has none. A ViewModel whose work
 * was still running on `Dispatchers.IO` when its test called `resetMain()` then failed to return to
 * Main, and kotlinx-coroutines-test reported that exception in whichever `runTest` came next. Such
 * leftovers now finish on this thread instead.
 *
 * Registered in `META-INF/services`; `app/build.gradle.kts` turns off the loader that ignores it.
 */
@OptIn(InternalCoroutinesApi::class)
class BackgroundMainDispatcherFactory : MainDispatcherFactory {
    /** Above the Android factory, below the one that implements `setMain`. */
    override val loadPriority: Int = Int.MAX_VALUE - 1

    override fun createDispatcher(allFactories: List<MainDispatcherFactory>): MainCoroutineDispatcher =
        BackgroundMain
}

private object BackgroundMain : MainCoroutineDispatcher() {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "test-background-main").apply { isDaemon = true }
    }

    override val immediate: MainCoroutineDispatcher get() = this

    override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)
}
