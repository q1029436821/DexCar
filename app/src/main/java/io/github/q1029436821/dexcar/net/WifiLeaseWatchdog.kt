package io.github.q1029436821.dexcar.net

/**
 * Backstop for a retained Wi-Fi request whose network disappeared without an onLost callback.
 * A single missing probe can be a transient capability update; require consecutive failures.
 */
internal class WifiLeaseWatchdog(private val requiredStaleProbes: Int = 2) {
    enum class Probe { ALIVE, GONE, UNKNOWN }
    enum class Decision { WAIT, RELEASE }

    init { require(requiredStaleProbes >= 1) }

    private var staleProbes = 0

    fun observe(probe: Probe): Decision = when (probe) {
        Probe.ALIVE -> {
            staleProbes = 0
            Decision.WAIT
        }
        Probe.UNKNOWN -> Decision.WAIT
        Probe.GONE -> {
            staleProbes++
            if (staleProbes >= requiredStaleProbes) Decision.RELEASE else Decision.WAIT
        }
    }
}