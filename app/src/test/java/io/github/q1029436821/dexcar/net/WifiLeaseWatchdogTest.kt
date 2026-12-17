package io.github.q1029436821.dexcar.net

import org.junit.Assert.assertEquals
import org.junit.Test

class WifiLeaseWatchdogTest {
    private val wait = WifiLeaseWatchdog.Decision.WAIT
    private val release = WifiLeaseWatchdog.Decision.RELEASE
    private val alive = WifiLeaseWatchdog.Probe.ALIVE
    private val gone = WifiLeaseWatchdog.Probe.GONE
    private val unknown = WifiLeaseWatchdog.Probe.UNKNOWN

    @Test fun aliveNetworkNeverReleases() {
        val watchdog = WifiLeaseWatchdog()
        repeat(10) { assertEquals(wait, watchdog.observe(alive)) }
    }

    @Test fun oneMissingProbeIsNotEnough() {
        val watchdog = WifiLeaseWatchdog()
        assertEquals(wait, watchdog.observe(gone))
        assertEquals(wait, watchdog.observe(alive))
        assertEquals(wait, watchdog.observe(gone))
    }

    @Test fun consecutiveMissingProbesRelease() {
        val watchdog = WifiLeaseWatchdog()
        assertEquals(wait, watchdog.observe(gone))
        assertEquals(release, watchdog.observe(gone))
        assertEquals(release, watchdog.observe(gone))
    }

    @Test fun unknownProbeDoesNotAdvanceOrClearFailureEvidence() {
        val watchdog = WifiLeaseWatchdog()
        assertEquals(wait, watchdog.observe(gone))
        assertEquals(wait, watchdog.observe(unknown))
        assertEquals(release, watchdog.observe(gone))
    }

    @Test fun aliveProbeResetsTheWatchdog() {
        val watchdog = WifiLeaseWatchdog()
        assertEquals(wait, watchdog.observe(gone))
        assertEquals(wait, watchdog.observe(alive))
        assertEquals(wait, watchdog.observe(gone))
        assertEquals(release, watchdog.observe(gone))
    }

    @Test fun configurableThreshold() {
        val watchdog = WifiLeaseWatchdog(requiredStaleProbes = 3)
        assertEquals(wait, watchdog.observe(gone))
        assertEquals(wait, watchdog.observe(gone))
        assertEquals(release, watchdog.observe(gone))
    }
}