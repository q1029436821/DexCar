package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoBitrateAdaptationPolicyTest {
    private fun newPolicy() = VideoBitrateAdaptationPolicy(
        windowMs = 2_500L,
        consecutiveLow = 2,
        lowRatio = 0.80,
        cooldownMs = 8_000L,
        stepFactor = 0.85,
        headroom = 0.92,
        minBitrate = 2_000_000,
    )

    @Test
    fun `two low-delivery windows step bitrate down below delivery headroom`() {
        val policy = newPolicy()
        // baseline
        assertNull(policy.onSample(0, 0, 300, 0, 1, 8_000_000, 6_000_000))
        // 1MB / 2.5s = 3.2Mbps，明显低于实测发送 6Mbps
        assertNull(policy.onSample(2_500, 1_000_000, 300, 50, 1, 8_000_000, 6_000_000))
        val target = policy.onSample(5_000, 2_000_000, 300, 100, 1, 8_000_000, 6_000_000)
        assertNotNull(target)
        // min(8M*0.85=6.8M, 3.2M*0.92=2.944M)
        assertEquals(2_944_000, target)
        assertEquals(3_200_000L, policy.lastDeliveryBps)
    }

    @Test
    fun `healthy delivery keeps bitrate untouched`() {
        val policy = newPolicy()
        assertNull(policy.onSample(0, 0, 200, 0, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(2_500, 1_900_000, 200, 50, 1, 8_000_000, 6_000_000))
        // 1.9MB/2.5s = 6.08Mbps ≥ 6M*0.8
        assertNull(policy.onSample(5_000, 3_800_000, 200, 100, 1, 8_000_000, 6_000_000))
    }

    @Test
    fun `stale tcp sample or non-online state resets baseline without adjusting`() {
        val policy = newPolicy()
        assertNull(policy.onSample(0, 0, 300, 0, 1, 8_000_000, 6_000_000))
        // sample age > 2s 不接受该窗口，基线重置
        assertNull(policy.onSample(2_500, 100_000, 2_500, 50, 1, 8_000_000, 6_000_000))
        // 重置后的第 1 个完整窗口只累计一次低吞吐
        assertNull(policy.onSample(5_000, 200_000, 300, 100, 1, 8_000_000, 6_000_000))
        // 重置后的第 2 个完整窗口才触发下调
        val target = policy.onSample(7_500, 300_000, 300, 150, 1, 8_000_000, 6_000_000)
        assertNotNull(target)
    }

    @Test
    fun `too few frames or frozen counters never trigger`() {
        val policy = newPolicy()
        assertNull(policy.onSample(0, 0, 300, 0, 1, 8_000_000, 6_000_000))
        // 只有 3 帧变化，可能是暂停/切源，不算拥塞
        assertNull(policy.onSample(2_500, 100_000, 300, 3, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(5_000, 200_000, 300, 6, 1, 8_000_000, 6_000_000))
        // 计数器没增长会重置基线
        assertNull(policy.onSample(7_500, 100_000, 300, 6, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(10_000, 100_000, 300, 6, 1, 8_000_000, 6_000_000))
    }

    @Test
    fun `cooldown delays repeated stepdown`() {
        val policy = newPolicy()
        assertNull(policy.onSample(0, 0, 200, 0, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(2_500, 1_000_000, 200, 50, 1, 8_000_000, 6_000_000))
        assertNotNull(policy.onSample(5_000, 2_000_000, 200, 100, 1, 8_000_000, 6_000_000))
        // 已经降到 2.944M，继续低交付
        assertNull(policy.onSample(7_500, 2_500_000, 200, 150, 1, 2_944_000, 2_900_000))
        // 第二个低窗口落在 8s 冷却期内 → 不调整
        assertNull(policy.onSample(10_000, 3_000_000, 200, 200, 1, 2_944_000, 2_900_000))
        // 冷却结束后再持续一个低窗口 → 允许再次下调
        assertNull(policy.onSample(12_500, 3_500_000, 200, 250, 1, 2_944_000, 2_900_000))
        val second = policy.onSample(15_000, 4_000_000, 200, 300, 1, 2_944_000, 2_900_000)
        assertNotNull(second)
        assertTrue(second!! in 2_000_000..2_500_000)
    }

    @Test
    fun `rejected runtime update disables further adaptation for encoder`() {
        val policy = newPolicy()
        policy.markUnsupported()
        assertNull(policy.onSample(0, 0, 200, 0, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(2_500, 1_000_000, 200, 50, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(5_000, 2_000_000, 200, 100, 1, 8_000_000, 6_000_000))
        assertTrue(policy.unsupported)
        policy.resetForNewEncoder()
        assertNull(policy.onSample(0, 0, 200, 0, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(2_500, 1_000_000, 200, 50, 1, 8_000_000, 6_000_000))
        assertNotNull(policy.onSample(5_000, 2_000_000, 200, 100, 1, 8_000_000, 6_000_000))
    }

    @Test
    fun `never drops below configured floor`() {
        val policy = newPolicy()
        assertNull(policy.onSample(0, 0, 200, 0, 1, 2_200_000, 2_100_000))
        assertNull(policy.onSample(2_500, 100_000, 200, 50, 1, 2_200_000, 2_100_000))
        assertNull(policy.onSample(5_000, 200_000, 200, 100, 1, 2_200_000, 2_100_000))
        // 当前已经等于下限时直接不工作
        assertNull(policy.onSample(7_500, 300_000, 200, 150, 1, 2_000_000, 2_000_000))
        assertNull(policy.onSample(10_000, 400_000, 200, 200, 1, 2_000_000, 2_000_000))
    }
}
