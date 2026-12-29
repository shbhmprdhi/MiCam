package com.example.feature.surveillance

import kotlin.math.abs

/**
 * Pure-Kotlin cross-camera correlation linker.
 * If camera A and camera B both detect `person` within [windowMs] (default 60s),
 * emits a `CROSS_CAM` correlation link (e.g., `"Gate → Doorway (24s apart)"`).
 */
class CrossCamLinker(
    private val windowMs: Long = DEFAULT_WINDOW_MS
) {
    data class PersonSighting(
        val eventId: String,
        val cameraDid: String,
        val cameraName: String,
        val zoneName: String,
        val timestampMs: Long
    )

    data class CrossCamLink(
        val firstEvent: PersonSighting,
        val secondEvent: PersonSighting,
        val deltaSec: Int,
        val summaryLabel: String
    )

    private val recentByCamera = LinkedHashMap<String, PersonSighting>()
    private val emittedPairs = LinkedHashSet<String>()

    fun recordPersonSighting(sighting: PersonSighting): CrossCamLink? {
        // Prune expired sightings
        val cutoff = sighting.timestampMs - windowMs
        recentByCamera.entries.removeAll { it.value.timestampMs < cutoff }

        val match = recentByCamera.values
            .filter { it.cameraDid != sighting.cameraDid }
            .maxByOrNull { it.timestampMs }

        recentByCamera[sighting.cameraDid] = sighting

        if (match == null) return null
        val pairKey = "${match.eventId}->${sighting.eventId}"
        if (pairKey in emittedPairs) return null
        emittedPairs.add(pairKey)
        if (emittedPairs.size > 128) {
            val first = emittedPairs.first()
            emittedPairs.remove(first)
        }

        val deltaSec = ((abs(sighting.timestampMs - match.timestampMs)) / 1000L).toInt().coerceAtLeast(1)
        val first = if (match.timestampMs <= sighting.timestampMs) match else sighting
        val second = if (match.timestampMs <= sighting.timestampMs) sighting else match
        return CrossCamLink(
            firstEvent = first,
            secondEvent = second,
            deltaSec = deltaSec,
            summaryLabel = "${first.zoneName} → ${second.zoneName} (${deltaSec}s apart)"
        )
    }

    fun reset() {
        recentByCamera.clear()
        emittedPairs.clear()
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 60_000L
    }
}
