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
    fun migratedWeChatWithoutRestartIsDetectedEvenWhenCurrentDensityLooksRight() {
        // 手机主屏的微信任务被系统搬到副屏 36：CurrentConfiguration 已写成 170dpi，
        // 但顶层 ActivityRecord 仍标记 displayChangedWithoutRestart=true，界面继续按旧密度画成巨型布局。
        val dump = """
            Display #36 (activities from top to bottom):
              * Task{3d06df3 #1629 type=standard A=10340:com.tencent.mm U=0 visible=true visibleRequested=true mode=freeform sz=1}
                mBounds=Rect(0, 40 - 640, 642)
                topResumedActivity=ActivityRecord{4813412 u0 com.tencent.mm/.ui.LauncherUI t1629}
                * Hist  #0: ActivityRecord{4813412 u0 com.tencent.mm/.ui.LauncherUI t1629}
                  compat={600dpi} theme=0x7f1202b7
                  CurrentConfiguration={0.9 460mcc1mnc ldltr sw567dp w602dp h567dp 170dpi nrml land winConfig={ mBounds=Rect(0, 40 - 640, 642)} s.7 themeSeq=0}
                  displayChangedWithoutRestart=true
                  mRecreateConfigMask=0
                * Hist  #1: ActivityRecord{111 u0 com.tencent.mm/.ui.LauncherUI t1629}
                  CurrentConfiguration={0.9 460mcc1mnc ldltr sw384dp w384dp h832dp 600dpi port winConfig={ mBounds=Rect(0, 0 - 1440, 3120)} s.2 themeSeq=0}
                  fixedRotationConfig={0.0 ?mcc0mnc ?localeList ?layoutDir sw384dp w384dp h832dp 600dpi nrml port mBounds=Rect(0, 0 - 1440, 3120)}
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 36)
        assertEquals("com.tencent.mm", task?.packageName)
        assertEquals(170, task?.densityDpi)
        assertTrue(task?.displayChangedWithoutRestart == true)
        // 历史 Hist #1 的 600dpi / fixedRotationConfig 不能串到顶层任务上。
        assertEquals(null, task?.fixedRotationTransformDpi)
        assertTrue(DexWindowControl.isStaleTask(task!!, 170))
    }

    @Test
    fun fixedRotationPhoneConfigOnTopActivityIsDetectedForAnyPackage() {
        // 真实 One UI 9 dump 里 fixedRotationConfig 的密度常是 ?density（没有数字），
        // 但 mBounds 仍是手机主屏的 1440×3120，比车机副屏 1280×720 大，必须据此识别。
        val dump = """
            Display #36 (activities from top to bottom):
              * Task{aaa #7832 type=standard A=10001:com.netease.cloudmusic U=0 visible=true visibleRequested=true mode=freeform sz=1}
                mBounds=Rect(0, 40 - 1280, 664)
                topResumedActivity=ActivityRecord{222 u0 com.netease.cloudmusic/.activity.PlayerActivity t7832}
                * Hist  #0: ActivityRecord{222 u0 com.netease.cloudmusic/.activity.PlayerActivity t7832}
                  CurrentConfiguration={0.9 460mcc1mnc ldltr sw587dp w1205dp h587dp 170dpi lrg land winConfig={ mBounds=Rect(0, 40 - 1280, 664)} s.7 themeSeq=0}
                  fixedRotationTransformState=com.android.server.wm.WindowToken${'$'}FixedRotationTransformState@abc
                  fixedRotationConfig={0.0 ?mcc0mnc ?localeList ?layoutDir sw384dp w384dp h832dp ?density nrml long port winConfig={ mBounds=Rect(0, 0 - 1440, 3120)}}
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 36)
        assertEquals(null, task?.fixedRotationTransformDpi)
        assertEquals(1440, task?.fixedRotationWidth)
        assertEquals(3120, task?.fixedRotationHeight)
        assertTrue(DexWindowControl.isStaleTask(task!!, 170, 1280, 720))
        // 同一份配置如果本来就在 1440×3120 屏幕上，就不算失配。
        assertFalse(DexWindowControl.isStaleTask(task, 170, 1600, 3200))
    }

    @Test
    fun realMigratedWeChatFilteredDumpIsDetectedByFixedRotationBounds() {
        // 取自 One UI 9 真机过滤 dump：fixedRotationConfig 密度是 ?density、mBounds 1440×3120，
        // 顶层 Hist 同时带 displayChangedWithoutRestart=true；即使去掉 displayChanged 也能靠尺寸识别。
        val dump = """
            Display #36 (activities from top to bottom):
              * Task{4992477 #1631 type=standard A=10340:com.tencent.mm U=0 visible=true visibleRequested=true mode=freeform translucent=false sz=1}
                mBounds=Rect(0, 40 - 640, 642)
                topResumedActivity=ActivityRecord{224062565 u0 com.tencent.mm/.ui.LauncherUI t1631}
                * Hist  #0: ActivityRecord{224062565 u0 com.tencent.mm/.ui.LauncherUI t1631}
                  mLastReportedActivityWindowInfo=ActivityWindowInfo{isEmbedded=false, taskBounds=Rect(0, 40 - 640, 642), taskFragmentBounds=Rect(0, 40 - 640, 642)}
                  CurrentConfiguration={0.9 460mcc1mnc ldltr sw567dp w602dp h567dp 170dpi nrml compactNeeded land winConfig={ mBounds=Rect(0, 40 - 640, 642)} s.11 themeSeq=0}
                  fixedRotationTransformState=com.android.server.wm.WindowToken${'$'}FixedRotationTransformState@e76efa
                  fixedRotationConfig={0.0 ?mcc0mnc ?localeList ?layoutDir sw384dp w384dp h832dp ?density nrml long port winConfig={ mBounds=Rect(0, 0 - 1440, 3120)}}
                  displayChangedWithoutRestart=true
              * Task{e647ebe #1620 type=home U=0 visible=true visibleRequested=true mode=fullscreen translucent=false sz=1}
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 36)
        assertEquals("com.tencent.mm", task?.packageName)
        assertEquals(640, task?.right)
        assertEquals(170, task?.densityDpi)
        assertEquals(1440, task?.fixedRotationWidth)
        assertEquals(3120, task?.fixedRotationHeight)
        assertTrue(task?.displayChangedWithoutRestart == true)
        assertTrue(DexWindowControl.isStaleTask(task!!, 170, 1280, 720))
    }

    @Test
    fun migratedNetEasePlayerIsRebuiltButNetEaseHomeIsLeftAlone() {
        fun dumpFor(activity: String) = """
            Display #36 (activities from top to bottom):
              * Task{bbb #1627 type=standard A=10360:com.netease.cloudmusic U=0 visible=true visibleRequested=true mode=freeform sz=1}
                mBounds=Rect(0, 40 - 1280, 664)
                topResumedActivity=ActivityRecord{333 u0 com.netease.cloudmusic/$activity t1627}
                * Hist  #0: ActivityRecord{333 u0 com.netease.cloudmusic/$activity t1627}
                  CurrentConfiguration={0.9 460mcc1mnc ldltr sw587dp w1205dp h587dp 170dpi lrg land winConfig={ mBounds=Rect(0, 40 - 1280, 664)} s.7 themeSeq=0}
                  displayChangedWithoutRestart=true
        """.trimIndent()
        val player = DexWindowControl.parseTopTaskFromActivities(dumpFor(".activity.PlayerActivity"), 36)
        assertTrue(player?.displayChangedWithoutRestart == true)
        assertTrue(DexWindowControl.isStaleTask(player!!, 170, 1280, 720))
        val home = DexWindowControl.parseTopTaskFromActivities(dumpFor(".activity.IconChangeDefaultAlias"), 36)
        assertFalse(DexWindowControl.isStaleTask(home!!, 170, 1280, 720))
    }

    @Test
    fun otherAppsWithDisplayChangedButHealthyLayoutAreNotRestarted() {
        // 普通应用能正常响应配置变化；即使系统标记跨屏未重建，也不应 cold start。
        val dump = """
            Display #36 (activities from top to bottom):
              * Task{ccc #1700 type=standard A=10086:com.example.notes U=0 visible=true visibleRequested=true mode=freeform sz=1}
                mBounds=Rect(0, 40 - 1280, 664)
                topResumedActivity=ActivityRecord{444 u0 com.example.notes/.MainActivity t1700}
                * Hist  #0: ActivityRecord{444 u0 com.example.notes/.MainActivity t1700}
                  CurrentConfiguration={0.9 460mcc1mnc ldltr sw587dp w1205dp h587dp 170dpi lrg land winConfig={ mBounds=Rect(0, 40 - 1280, 664)} s.7 themeSeq=0}
                  displayChangedWithoutRestart=true
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 36)
        assertTrue(task?.displayChangedWithoutRestart == true)
        assertFalse(DexWindowControl.isStaleTask(task!!, 170, 1280, 720))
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
