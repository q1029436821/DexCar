package io.github.q1029436821.dexcar.headunit

import org.junit.Assert.assertTrue
import org.junit.Test

class M11ProProfileTest {
    @Test fun m11ProKeepsVerifiedScreenResourceLifecycleEvenWithFreshSettings() {
        val profile = HeadUnitProfiles.M11PRO
        assertTrue(profile.screenResourceLifecycleEnabled(userEnabled = false))
        assertTrue(profile.connectionPolicy().screenResourceLifecycleEnabled(userEnabled = false))
    }
}