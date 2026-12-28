package me.vwave.onefinder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Decides how long to pause before reconnecting. The first retry is immediate, because a pause can
 * outlast the moment the phone stays awake after losing the link. Links that keep failing soon after
 * they come up are spaced out, so a tracker at the edge of range drains neither battery.
 */
class Backoff {
    private var failures = 0

    /** [connectedFor] is how long the last connection lasted, or null if there was none. */
    fun next(connectedFor: Duration?): Duration {
        if (connectedFor != null && connectedFor >= STABLE) failures = 0
        val pause = if (failures == 0) Duration.ZERO else FIRST_PAUSE * (1 shl (failures - 1).coerceAtMost(MAX_DOUBLINGS))
        failures++
        return pause.coerceAtMost(LONGEST_PAUSE)
    }

    private companion object {
        val STABLE = 1.minutes
        val FIRST_PAUSE = 1.seconds
        val LONGEST_PAUSE = 5.minutes
        const val MAX_DOUBLINGS = 10
    }
}
