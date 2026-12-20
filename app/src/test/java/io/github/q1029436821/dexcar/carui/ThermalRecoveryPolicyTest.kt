package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThermalRecoveryPolicyTest {
    @Test
    fun `cooling from critical requires sustained moderate hold`() {
        val policy = ThermalRecoveryPolicy(holdMs = 60_000L, cooldownMs = 180_000L)
        assertNull(policy.observe(1_000L, appliedLevel = 4, currentStatus = 2))
        assertNull(policy.observe(30_000L, appliedLevel = 4, currentStatus = 2))
        assertEquals(2, policy.observe(61_000L, appliedLevel = 4, currentStatus = 2))
    }

    @Test
    fun `severe is not enough to recover critical or severe`() {
        val policy = ThermalRecoveryPolicy(holdMs = 60_000L, cooldownMs = 180_000L)
        assertNull(policy.observe(1_000L, appliedLevel = 4, currentStatus = 3))
        assertNull(policy.observe(120_000L, appliedLevel = 4, currentStatus = 3))
        // 升回 severe 会重置 moderate 计时
        assertNull(policy.observe(1_000L, appliedLevel = 4, currentStatus = 2))
        assertNull(policy.observe(40_000L, appliedLevel = 4, currentStatus = 3))
        assertNull(policy.observe(100_000L, appliedLevel = 4, currentStatus = 2))
        assertEquals(2, policy.observe(160_000L, appliedLevel = 4, currentStatus = 2))
    }

    @Test
    fun `cooldown blocks repeated recovery rebuilds`() {
        val policy = ThermalRecoveryPolicy(holdMs = 60_000L, cooldownMs = 180_000L)
        assertNull(policy.observe(0L, 4, 2))
        assertEquals(2, policy.observe(60_000L, 4, 2))
        // 即使又持续凉了 60s，冷却期内也不允许再触发
        assertNull(policy.observe(60_000L, 4, 2))
        assertNull(policy.observe(120_000L, 4, 2))
        assertNull(policy.observe(180_000L, 4, 2))
        assertNull(policy.observe(239_000L, 4, 2))
        assertEquals(2, policy.observe(240_000L, 4, 2))
    }

    @Test
    fun `no recovery when nothing was applied or already cooled`() {
        val policy = ThermalRecoveryPolicy(holdMs = 1_000L, cooldownMs = 1_000L)
        assertNull(policy.observe(1_000L, 0, 2))
        assertNull(policy.observe(10_000L, 2, 2))
    }
}
