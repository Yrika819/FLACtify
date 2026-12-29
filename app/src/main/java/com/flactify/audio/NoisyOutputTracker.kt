package com.flactify.audio

/**
 * Tells a Bluetooth disconnect apart from an unplugged cable when `ACTION_AUDIO_BECOMING_NOISY`
 * arrives. The broadcast does not name the device, and the platform may deliver it before or
 * after the device leaves the connected list, so recent removals count as evidence too.
 *
 * Anything short of clear Bluetooth evidence is reported as "not Bluetooth": pausing needlessly
 * is safer than continuing on the loudspeaker after a cable was pulled.
 */
internal class NoisyOutputTracker(private val clockMs: () -> Long) {
    data class Output(val id: Int, val type: AudioRouteType)

    private val connected = LinkedHashMap<Int, Output>()
    private val removed = LinkedHashMap<Int, Pair<Output, Long>>()

    fun onAdded(outputs: List<Output>) {
        outputs.forEach {
            connected[it.id] = it
            removed.remove(it.id)
        }
    }

    fun onRemoved(outputs: List<Output>) {
        outputs.forEach {
            connected.remove(it.id)
            removed[it.id] = it to clockMs()
        }
    }

    /** @param connectedNow outputs the platform lists at this moment. */
    fun isBluetoothDisconnect(connectedNow: List<Output>, route: AudioRouteInfo?): Boolean {
        val oldestRelevant = clockMs() - REMOVAL_EVIDENCE_WINDOW_MS
        removed.values.removeAll { (_, removedAt) -> removedAt < oldestRelevant }

        val nowIds = connectedNow.mapTo(HashSet()) { it.id }
        val gone = removed.values.map { it.first } + connected.values.filter { it.id !in nowIds }
        val candidates = connectedNow + gone
        if (candidates.none { it.type == AudioRouteType.BLUETOOTH }) return false
        if (candidates.none { it.type in CABLED }) return true

        return gone.none { it.type in CABLED } &&
            route?.type == AudioRouteType.BLUETOOTH &&
            (route.confidence == RouteConfidence.ROUTING_PREDICTION ||
                route.confidence == RouteConfidence.ACTIVE_ROUTE)
    }

    private companion object {
        /** The platform delays the actual disconnect by about a second after the broadcast. */
        const val REMOVAL_EVIDENCE_WINDOW_MS = 5_000L
        val CABLED = setOf(AudioRouteType.WIRED, AudioRouteType.USB, AudioRouteType.HDMI)
    }
}

/** The Bluetooth setting only exempts Bluetooth; every other noisy event pauses. */
internal fun shouldPauseForBecomingNoisy(
    bluetoothDisconnect: Boolean,
    pauseOnBluetoothDisconnect: Boolean
): Boolean = !bluetoothDisconnect || pauseOnBluetoothDisconnect
