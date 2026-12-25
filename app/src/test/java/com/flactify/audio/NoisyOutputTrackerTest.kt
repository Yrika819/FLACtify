package com.flactify.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoisyOutputTrackerTest {
    private var nowMs = 100_000L
    private val tracker = NoisyOutputTracker { nowMs }

    private val speaker = NoisyOutputTracker.Output(1, AudioRouteType.BUILTIN_SPEAKER)
    private val bluetooth = NoisyOutputTracker.Output(2, AudioRouteType.BLUETOOTH)
    private val wired = NoisyOutputTracker.Output(3, AudioRouteType.WIRED)
    private val usb = NoisyOutputTracker.Output(4, AudioRouteType.USB)

    private val predictedBluetooth =
        AudioRouteInfo(AudioRouteType.BLUETOOTH, null, RouteConfidence.ROUTING_PREDICTION)
    private val guessedBluetooth =
        AudioRouteInfo(AudioRouteType.BLUETOOTH, null, RouteConfidence.CONNECTED_DEVICES_ONLY)

    @Test
    fun `Bluetooth still listed when the broadcast arrives is a Bluetooth disconnect`() {
        tracker.onAdded(listOf(speaker, bluetooth))
        assertTrue(tracker.isBluetoothDisconnect(listOf(speaker, bluetooth), guessedBluetooth))
    }

    @Test
    fun `Bluetooth already removed before the broadcast is a Bluetooth disconnect`() {
        tracker.onAdded(listOf(speaker, bluetooth))
        tracker.onRemoved(listOf(bluetooth))
        nowMs += 1_000
        assertTrue(tracker.isBluetoothDisconnect(listOf(speaker), null))
    }

    @Test
    fun `Bluetooth gone from the list before its removal callback is a Bluetooth disconnect`() {
        tracker.onAdded(listOf(speaker, bluetooth))
        assertTrue(tracker.isBluetoothDisconnect(listOf(speaker), null))
    }

    @Test
    fun `wired and USB unplug are never Bluetooth disconnects`() {
        for (output in listOf(wired, usb)) {
            val tracker = NoisyOutputTracker { nowMs }
            tracker.onAdded(listOf(speaker, output))
            assertFalse(tracker.isBluetoothDisconnect(listOf(speaker, output), null))
            assertFalse(tracker.isBluetoothDisconnect(listOf(speaker), null))
            tracker.onRemoved(listOf(output))
            assertFalse(tracker.isBluetoothDisconnect(listOf(speaker), null))
        }
    }

    @Test
    fun `wired unplug shortly after a Bluetooth disconnect is not mistaken for Bluetooth`() {
        tracker.onAdded(listOf(speaker, bluetooth, wired))
        tracker.onRemoved(listOf(bluetooth))
        nowMs += 1_000
        assertFalse(tracker.isBluetoothDisconnect(listOf(speaker, wired), null))
        assertFalse(tracker.isBluetoothDisconnect(listOf(speaker), null))
    }

    @Test
    fun `wired unplug while Bluetooth stays connected is not a Bluetooth disconnect`() {
        tracker.onAdded(listOf(speaker, bluetooth, wired))
        tracker.onRemoved(listOf(wired))
        assertFalse(tracker.isBluetoothDisconnect(listOf(speaker, bluetooth), predictedBluetooth))
    }

    @Test
    fun `with both still connected only a routing prediction can identify Bluetooth`() {
        val connected = listOf(speaker, bluetooth, usb)
        tracker.onAdded(connected)
        assertTrue(tracker.isBluetoothDisconnect(connected, predictedBluetooth))
        // Below API 33 Bluetooth merely wins a fixed precedence list, which proves nothing.
        assertFalse(tracker.isBluetoothDisconnect(connected, guessedBluetooth))
    }

    @Test
    fun `an old Bluetooth removal is not evidence and unknown never counts as Bluetooth`() {
        tracker.onAdded(listOf(speaker, bluetooth))
        tracker.onRemoved(listOf(bluetooth))
        nowMs += 60_000
        assertFalse(tracker.isBluetoothDisconnect(listOf(speaker), null))
        assertFalse(NoisyOutputTracker { nowMs }.isBluetoothDisconnect(emptyList(), null))
    }

    @Test
    fun `only a Bluetooth disconnect with the setting off keeps playing`() {
        assertFalse(shouldPauseForBecomingNoisy(bluetoothDisconnect = true, pauseOnBluetoothDisconnect = false))
        assertTrue(shouldPauseForBecomingNoisy(bluetoothDisconnect = true, pauseOnBluetoothDisconnect = true))
        assertTrue(shouldPauseForBecomingNoisy(bluetoothDisconnect = false, pauseOnBluetoothDisconnect = false))
        assertTrue(shouldPauseForBecomingNoisy(bluetoothDisconnect = false, pauseOnBluetoothDisconnect = true))
    }
}
