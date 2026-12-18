package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 跨显示迁移任务的密度失配检测（微信从手机主屏 600dpi 迁到车机副屏 170dpi 后布局不重建）。 */
class DexWindowControlDensityTest {
    @Test
    fun parsesCurrentConfigurationDensityFromFilteredDump() {
        val dump = """
            Display #38 (activities from top to bottom):
              * Task{ed2086f #7829 name=Desk type=undefined U=0 visible=true visibleRequested=true mode=freeform translucent=true sz=2}
                mCreatedByOrganizer=true
                * Task{db48a2d #7831 type=standard A=10340:com.tencent.mm U=0 rootTaskId=7829 visible=true visibleRequested=true mode=freeform translucent=false sz=1}
                  mBounds=Rect(0, 0 - 1280, 664)
                    CurrentConfiguration={0.9 460mcc1mnc [zh_CN_#Hans] ldltr sw625dp w1205dp h625dp 170dpi lrg long compactNeeded land -touch -keyb/v/h -nav/h winConfig={ mBounds=Rect(0, 0 - 1280, 664)} s.19 themeSeq=0}
                  topResumedActivity=ActivityRecord{241870908 u0 com.tencent.mm/.ui.LauncherUI t7831}
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 38)
        assertEquals("com.tencent.mm", task?.packageName)
        assertEquals(7831, task?.taskId)
        assertEquals(170, task?.densityDpi)
        assertFalse(DexWindowControl.isStaleTaskDensity(task?.densityDpi, 170))
    }

    @Test
    fun stalePhoneDensityOnOverlayDisplayIsDetected() {
        val dump = """
            Display #38 (activities from top to bottom):
              * Task{db48a2d #7790 type=standard A=10340:com.tencent.mm U=0 visible=true visibleRequested=true mode=freeform translucent=false sz=1}
                mBounds=Rect(0, 0 - 1280, 664)
                  CurrentConfiguration={0.9 460mcc1mnc [zh_CN_#Hans] ldltr sw226dp w226dp h459dp 600dpi lrg long compactNeeded land winConfig={ mBounds=Rect(0, 0 - 1280, 664)} s.32 themeSeq=0}
                topResumedActivity=ActivityRecord{241870908 u0 com.tencent.mm/.ui.LauncherUI t7790}
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 38)
        assertEquals(600, task?.densityDpi)
        assertTrue(DexWindowControl.isStaleTaskDensity(task?.densityDpi, 170))
        assertTrue(DexWindowControl.isStaleTaskDensity(600, 180))
    }

    @Test
    fun densityThresholdIgnoresSmallNormalizationDifferences() {
        assertFalse(DexWindowControl.isStaleTaskDensity(170, 180))
        assertFalse(DexWindowControl.isStaleTaskDensity(180, 170))
        assertFalse(DexWindowControl.isStaleTaskDensity(600, 600))
        assertFalse(DexWindowControl.isStaleTaskDensity(null, 170))
        assertFalse(DexWindowControl.isStaleTaskDensity(0, 170))
        assertFalse(DexWindowControl.isStaleTaskDensity(600, 0))
    }

    @Test
    fun staleOverlayTaskPackagesFlagsOnlyMismatchedAppsOnOverlayDisplay() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Task{aaa #7001 type=standard A=10340:com.tencent.mm U=0 visible=true mode=fullscreen}
                mBounds=Rect(0, 0 - 1440, 3120)
                  CurrentConfiguration={0.9 460mcc1mnc ldltr sw384dp w384dp h798dp 600dpi port winConfig={ mBounds=Rect(0, 0 - 1440, 3120)} s.1 themeSeq=0}
            Display #38 (activities from top to bottom):
              * Task{bbb #7829 name=Desk type=undefined U=0 visible=true mode=freeform sz=2}
                * Task{ccc #7831 type=standard A=10340:com.tencent.mm U=0 rootTaskId=7829 visible=true mode=freeform}
                  mBounds=Rect(0, 0 - 1280, 664)
                    CurrentConfiguration={0.9 460mcc1mnc ldltr sw226dp w226dp h459dp 600dpi land winConfig={ mBounds=Rect(0, 0 - 1280, 664)} s.2 themeSeq=0}
                * Task{ddd #7832 type=standard A=10001:com.netease.cloudmusic U=0 rootTaskId=7829 visible=true mode=freeform}
                  mBounds=Rect(0, 0 - 1280, 664)
                    CurrentConfiguration={0.9 460mcc1mnc ldltr sw625dp w1205dp h625dp 170dpi land winConfig={ mBounds=Rect(0, 0 - 1280, 664)} s.3 themeSeq=0}
              * Task{eee #7828 type=home I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=true mode=fullscreen}
                CurrentConfiguration={0.9 460mcc1mnc ldltr sw678dp w1205dp h678dp 600dpi land winConfig={ mBounds=Rect(0, 0 - 1280, 720)} s.4 themeSeq=0}
        """.trimIndent()
        val targets = DexWindowControl.staleOverlayTaskPackages(dump, mapOf(38 to 170))
        assertEquals(setOf("com.tencent.mm"), targets)
        // 自身包被排除时不 force-stop 自己。
        val excluded = DexWindowControl.staleOverlayTaskPackages(dump, mapOf(38 to 170), setOf("com.tencent.mm"))
        assertTrue(excluded.isEmpty())
        // 没有 overlay 屏时不产生任何清理目标。
        assertTrue(DexWindowControl.staleOverlayTaskPackages(dump, emptyMap()).isEmpty())
    }
}
