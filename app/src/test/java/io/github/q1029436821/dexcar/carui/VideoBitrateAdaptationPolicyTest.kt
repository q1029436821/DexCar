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
    fun `high tcp rtt drops bitrate even when ack delivery ratio looks healthy`() {
        val policy = newPolicy()
        // 前两次采样 RTT 只有 16ms，不动作
        assertNull(policy.onSample(1_000, 500_000, 200, 100, 1, 6_000_000, 5_000_000,
            rttUs = 16_000, deliveryBytesPerSec = 700_000, queuedBytes = 54_000))
        // 20:53 日志同款：RTT 184ms，ACK 仍以 ~5Mbps 缓慢前进
        assertNull(policy.onSample(2_000, 1_100_000, 200, 130, 1, 6_000_000, 5_000_000,
            rttUs = 184_000, deliveryBytesPerSec = 627_000, queuedBytes = 54_000))
        val target = policy.onSample(3_000, 1_700_000, 200, 160, 1, 6_000_000, 5_000_000,
            rttUs = 184_000, deliveryBytesPerSec = 627_000, queuedBytes = 54_000)
        assertNotNull(target)
        // min(6M*0.65=3.9M, 627000*8*0.55=2.7588M)
        assertEquals(2_758_800, target)
        assertEquals("tcp_congestion", policy.lastTrigger)
        assertEquals(5_016_000L, policy.lastDeliveryBps)
    }

    @Test
    fun `sustained congestion steps down again after short cooldown until floor`() {
        val policy = newPolicy()
        assertNull(policy.onSample(1_000, 0, 200, 100, 1, 6_000_000, 5_000_000,
            rttUs = 180_000, queuedBytes = 54_000))
        val first = policy.onSample(2_000, 500_000, 200, 130, 1, 6_000_000, 5_000_000,
            rttUs = 180_000, queuedBytes = 54_000)
        assertNotNull(first)
        assertEquals(3_900_000, first) // 无 delivery 时用 current*0.65
        // 2.5s 冷却未到：不连续下调
        assertNull(policy.onSample(3_000, 1_000_000, 200, 160, 1, first!!, 4_000_000,
            rttUs = 200_000, queuedBytes = 80_000))
        // 冷却 2.5s 结束且再次连续拥塞 → 继续按 0.65 下调到 2.535M
        val second = policy.onSample(4_500, 1_500_000, 200, 190, 1, first, 4_000_000,
            rttUs = 220_000, queuedBytes = 120_000)
        assertNotNull(second)
        assertTrue(second!! in 2_500_000..2_600_000)
        // 再持续拥塞并满足冷却后降到配置下限 2M，不会无限下调
        assertNull(policy.onSample(5_500, 2_000_000, 200, 220, 1, second, 3_500_000,
            rttUs = 260_000, queuedBytes = 200_000))
        val third = policy.onSample(7_000, 2_500_000, 200, 250, 1, second, 3_500_000,
            rttUs = 260_000, queuedBytes = 200_000)
        assertNotNull(third)
        assertTrue(third!! in 2_000_000..2_050_000)
        assertNull(policy.onSample(8_000, 3_000_000, 200, 280, 1, third, 3_000_000,
            rttUs = 260_000, queuedBytes = 200_000))
    }

    @Test
    fun `single rtt spike or stale congestion sample does not trigger fast stepdown`() {
        val policy = newPolicy()
        assertNull(policy.onSample(1_000, 0, 200, 100, 1, 6_000_000, 5_000_000,
            rttUs = 300_000, deliveryBytesPerSec = 600_000))
        // 下一次 RTT 恢复，连续计数清零
        assertNull(policy.onSample(2_000, 500_000, 200, 130, 1, 6_000_000, 5_000_000,
            rttUs = 30_000, deliveryBytesPerSec = 600_000))
        assertNull(policy.onSample(3_000, 1_000_000, 200, 160, 1, 6_000_000, 5_000_000,
            rttUs = 300_000, deliveryBytesPerSec = 600_000))
        // 采样过期时不接受拥塞判断
        assertNull(policy.onSample(4_000, 1_500_000, 2_500, 190, 1, 6_000_000, 5_000_000,
            rttUs = 300_000, deliveryBytesPerSec = 600_000))
        assertNull(policy.onSample(5_000, 2_000_000, 200, 220, 1, 6_000_000, 5_000_000,
            rttUs = 300_000, deliveryBytesPerSec = 600_000))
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
    private fun newRecoveryPolicy() = VideoBitrateAdaptationPolicy(
        windowMs = 2_500L,
        consecutiveLow = 2,
        lowRatio = 0.80,
        cooldownMs = 8_000L,
        stepFactor = 0.85,
        headroom = 0.92,
        minBitrate = 2_000_000,
        warmupMs = 0L,
        recoveryStableMs = 5_000L,
        recoveryStepFactor = 1.35,
        recoveryHeadroom = 0.70,
        recoveryMinRatio = 0.95,
    )

    @Test
    fun `warmup ignores cold-start low deliveries before adapting`() {
        val policy = VideoBitrateAdaptationPolicy(
            windowMs = 2_500L, consecutiveLow = 2, lowRatio = 0.80, cooldownMs = 8_000L,
            stepFactor = 0.85, headroom = 0.92, minBitrate = 2_000_000, warmupMs = 8_000L,
        )
        assertNull(policy.onSample(0, 0, 200, 0, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(2_500, 500_000, 200, 50, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(5_000, 1_000_000, 200, 100, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(7_500, 1_500_000, 200, 150, 1, 8_000_000, 6_000_000))
        // 宽限期结束后重新累计完整窗口：第 1 个低窗口不降，第 2 个才降。
        assertNull(policy.onSample(10_000, 2_000_000, 200, 200, 1, 8_000_000, 6_000_000))
        assertNotNull(policy.onSample(12_500, 2_500_000, 200, 250, 1, 8_000_000, 6_000_000))
    }

    @Test
    fun `stable healthy delivery recovers bitrate up to configured ceiling`() {
        val policy = newRecoveryPolicy()
        // 先真实降到下限 2M（基线 + 2 个低窗口）。
        assertNull(policy.onSample(0, 0, 200, 0, 1, 8_000_000, 6_000_000))
        assertNull(policy.onSample(2_500, 500_000, 200, 50, 1, 8_000_000, 6_000_000))
        val down = policy.onSample(5_000, 1_000_000, 200, 100, 1, 8_000_000, 6_000_000)
        assertEquals(2_000_000, down)
        // 到达下限后链路恢复：交付 1.8MB/2.5s = 5.76Mbps，健康状态累计 5s。
        assertNull(policy.onSample(7_500, 3_800_000, 200, 150, 1, 2_000_000, 6_000_000, maxBitrate = 8_000_000))
        assertNull(policy.onSample(10_000, 5_600_000, 200, 200, 1, 2_000_000, 6_000_000, maxBitrate = 8_000_000))
        // 仍在 8s 下调冷却期内，不立即反弹。
        assertNull(policy.onSample(12_500, 7_400_000, 200, 250, 1, 2_000_000, 6_000_000, maxBitrate = 8_000_000))
        val up = policy.onSample(15_000, 9_200_000, 200, 300, 1, 2_000_000, 6_000_000, maxBitrate = 8_000_000)
        assertNotNull(up)
        // max(2M*1.35=2.7M, 5.76M*0.70=4.032M)
        assertEquals(4_032_000, up)
        assertEquals(VideoBitrateAdaptationPolicy.TRIGGER_RECOVERY, policy.lastTrigger)
    }

    @Test
    fun `high delivery ratio suppresses false-positive rtt or moderate queue congestion`() {
        val policy = newPolicy()
        // 16:11:22 log case: delivery=20915kbps >> sent=3692kbps, rtt=173ms, outq=40KB
        assertNull(policy.onSample(1_000, 500_000, 200, 100, 1, 4_050_000, 3_692_000,
            rttUs = 173_000, deliveryBytesPerSec = 2_614_375, queuedBytes = 40_960))
        assertNull(policy.onSample(2_000, 1_000_000, 200, 130, 1, 4_050_000, 3_692_000,
            rttUs = 173_000, deliveryBytesPerSec = 2_614_375, queuedBytes = 40_960))
        // 15:55:43 log case: delivery=13721kbps >> sent=2634kbps, rtt=13ms, outq=413KB
        assertNull(policy.onSample(3_000, 1_500_000, 200, 160, 1, 6_500_000, 2_634_000,
            rttUs = 13_000, deliveryBytesPerSec = 1_715_125, queuedBytes = 422_912))
        assertNull(policy.onSample(4_000, 2_000_000, 200, 190, 1, 6_500_000, 2_634_000,
            rttUs = 13_000, deliveryBytesPerSec = 1_715_125, queuedBytes = 422_912))
    }

    @Test
    fun `severe queue with high rtt needs sustained samples even when delivery looks high`() {
        val policy = newPolicy()
        // 16:14:46 log case: delivery=4861kbps, sent=3444kbps, rtt=279ms, outq=333KB (> 2 * 160KB)
        assertNull(policy.onSample(1_000, 500_000, 200, 100, 1, 3_553_000, 3_444_000,
            rttUs = 279_000, deliveryBytesPerSec = 607_625, queuedBytes = 340_992))
        assertNull(policy.onSample(2_000, 1_000_000, 200, 130, 1, 3_553_000, 3_444_000,
            rttUs = 279_000, deliveryBytesPerSec = 607_625, queuedBytes = 340_992))
        val target = policy.onSample(3_000, 1_500_000, 200, 160, 1, 3_553_000, 3_444_000,
            rttUs = 279_000, deliveryBytesPerSec = 607_625, queuedBytes = 340_992)
        assertNotNull(target)
        assertEquals(VideoBitrateAdaptationPolicy.TRIGGER_CONGESTION, policy.lastTrigger)
    }

    @Test
    fun `healthy delivery ratio with moderate outq never cuts bitrate`() {
        val policy = newPolicy()
        // 20:51:02 log case: delivery=12899kbps > sent=11109kbps (1.16x), rtt=57ms, outq=312KB.
        // 312KB 虽高于普通 160KB 阈值，但未达 2x 严重队列阈值，不应把 6500kbps 砍到 4225kbps。
        repeat(6) { index ->
            assertNull(policy.onSample(1_000L + index * 300, 500_000L + index * 400_000, 164, 100L + index * 10,
                1, 6_500_000, 11_109_000,
                rttUs = 57_000, deliveryBytesPerSec = 1_612_375, queuedBytes = 312 * 1024))
        }
    }

    @Test
    fun `severe queue interrupted before streak completes resets counter`() {
        val policy = newPolicy()
        // 两次严重队列后队列回落，第三次恢复正常再重新累计，不能沿用之前的两次计数直接触发。
        assertNull(policy.onSample(1_000, 500_000, 200, 100, 1, 6_500_000, 5_000_000,
            rttUs = 280_000, deliveryBytesPerSec = 900_000, queuedBytes = 360 * 1024))
        assertNull(policy.onSample(2_000, 1_000_000, 200, 130, 1, 6_500_000, 5_000_000,
            rttUs = 280_000, deliveryBytesPerSec = 900_000, queuedBytes = 360 * 1024))
        assertNull(policy.onSample(3_000, 1_500_000, 200, 160, 1, 6_500_000, 5_000_000,
            rttUs = 280_000, deliveryBytesPerSec = 900_000, queuedBytes = 200 * 1024))
        assertNull(policy.onSample(4_000, 2_000_000, 200, 190, 1, 6_500_000, 5_000_000,
            rttUs = 280_000, deliveryBytesPerSec = 900_000, queuedBytes = 360 * 1024))
        assertNull(policy.onSample(5_000, 2_500_000, 200, 220, 1, 6_500_000, 5_000_000,
            rttUs = 280_000, deliveryBytesPerSec = 900_000, queuedBytes = 360 * 1024))
        assertNotNull(policy.onSample(6_000, 3_000_000, 200, 250, 1, 6_500_000, 5_000_000,
            rttUs = 280_000, deliveryBytesPerSec = 900_000, queuedBytes = 360 * 1024))
    }

    @Test
    fun `recovery never exceeds ceiling or target when link is only barely healthy`() {
        val policy = newRecoveryPolicy()
        assertNull(policy.onSample(0, 0, 200, 0, 1, 2_000_000, 2_000_000, maxBitrate = 2_500_000))
        assertNull(policy.onSample(2_500, 800_000, 200, 50, 1, 2_000_000, 2_000_000, maxBitrate = 2_500_000))
        assertNull(policy.onSample(5_000, 1_600_000, 200, 100, 1, 2_000_000, 2_000_000, maxBitrate = 2_500_000))
        val up = policy.onSample(7_500, 2_400_000, 200, 150, 1, 2_000_000, 2_000_000, maxBitrate = 2_500_000)
        assertNotNull(up)
        assertTrue(up!! <= 2_500_000)
    }

}
