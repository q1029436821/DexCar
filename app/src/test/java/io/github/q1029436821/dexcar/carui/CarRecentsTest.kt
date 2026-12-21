package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarRecentsTest {
    private val dump = """
        Display #137 (activities from top to bottom):
          * Task{a1 #900 type=recents I=com.sec.android.app.launcher/com.android.quickstep.RecentsActivity U=0 visible=true mode=fullscreen}
            topResumedActivity=ActivityRecord{1 u0 com.sec.android.app.launcher/com.android.quickstep.RecentsActivity t900}
          * Task{a2 #901 type=standard A=10437:io.github.q1029436821.dexcar U=0 visible=true mode=fullscreen}
            topResumedActivity=ActivityRecord{2 u0 io.github.q1029436821.dexcar/io.github.q1029436821.dexcar.carui.CarRecentsActivity t901}
          * Task{a3 #902 name=Desk type=undefined U=0 visible=true mode=freeform sz=2}
            * Task{a4 #903 type=standard A=10386:com.ss.android.ugc.aweme U=0 rootTaskId=902 visible=false mode=freeform}
              mBounds=Rect(0, 0 - 1280, 664)
              topResumedActivity=ActivityRecord{3 u0 com.ss.android.ugc.aweme/.splash.SplashActivity t903}
            * Task{a5 #904 type=standard I=com.baidu.BaiduMap/com.baidu.baidumaps.MainActivity U=0 rootTaskId=902 visible=false mode=freeform}
              topResumedActivity=ActivityRecord{4 u0 com.baidu.BaiduMap/com.baidu.baidumaps.WelcomeScreen.Alias0 t904}
          * Task{a6 #905 type=home I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=false mode=fullscreen}
            topResumedActivity=ActivityRecord{5 u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher t905}
        Display #0 (activities from top to bottom):
          * Task{b1 #906 type=standard A=10340:com.tencent.mm U=0 visible=true mode=fullscreen}
            topResumedActivity=ActivityRecord{6 u0 com.tencent.mm/.ui.LauncherUI t906}
    """.trimIndent()

    @Test
    fun `lists only app leaf tasks on target display in system order`() {
        val list = DexWindowControl.parseRecentTasks(dump, 137)
        assertEquals(listOf(903, 904), list.map { it.taskId })
        assertEquals(listOf("com.ss.android.ugc.aweme", "com.baidu.BaiduMap"), list.map { it.packageName })
        assertEquals(".splash.SplashActivity", list[0].activity)
        assertEquals("com.baidu.baidumaps.WelcomeScreen.Alias0", list[1].activity)
    }

    @Test
    fun `other display tasks never leak into recents panel`() {
        val list = DexWindowControl.parseRecentTasks(dump, 0)
        assertEquals(listOf(906), list.map { it.taskId })
        assertEquals("com.tencent.mm", list.single().packageName)
        assertEquals(".ui.LauncherUI", list.single().activity)
    }

    @Test
    fun `same package keeps only topmost task`() {
        val duplicate = """
            Display #9 (activities from top to bottom):
              * Task{d1 #701 type=standard A=10340:com.tencent.mm U=0 visible=false mode=fullscreen}
                topResumedActivity=ActivityRecord{1 u0 com.tencent.mm/.ui.LauncherUI t701}
              * Task{d2 #702 type=standard A=10340:com.tencent.mm U=0 visible=false mode=fullscreen}
                topResumedActivity=ActivityRecord{2 u0 com.tencent.mm/.plugin.webview.ui.tools.WebViewUI t702}
              * Task{d3 #703 type=standard A=10203:com.netease.cloudmusic U=0 visible=false mode=fullscreen}
                topResumedActivity=ActivityRecord{3 u0 com.netease.cloudmusic/.activity.PlayerActivity t703}
        """.trimIndent()
        val list = DexWindowControl.parseRecentTasks(duplicate, 9)
        assertEquals(listOf(701, 703), list.map { it.taskId })
        assertEquals("com.tencent.mm", list[0].packageName)
    }

    @Test
    fun `activity dump with no display section returns empty`() {
        val list = DexWindowControl.parseRecentTasks("cmd: Failure calling service activity", 137)
        assertTrue(list.isEmpty())
    }

    @Test
    fun `task component handles relative and full activity names`() {
        val relative = DexWindowControl.DeckTask(1, "com.tencent.mm", 0, 0, ".ui.LauncherUI")
        assertEquals("com.tencent.mm/com.tencent.mm.ui.LauncherUI", DexWindowControl.taskComponent(relative))
        val full = DexWindowControl.DeckTask(2, "com.netease.cloudmusic", 0, 0, "com.netease.cloudmusic.activity.PlayerActivity")
        assertEquals(
            "com.netease.cloudmusic/com.netease.cloudmusic.activity.PlayerActivity",
            DexWindowControl.taskComponent(full),
        )
        val bare = DexWindowControl.DeckTask(3, "com.example.app", 0, 0, "MainActivity")
        assertEquals("com.example.app/com.example.app.MainActivity", DexWindowControl.taskComponent(bare))
        assertNull(DexWindowControl.taskComponent(DexWindowControl.DeckTask(4, "com.example.app", 0, 0, null)))
    }

    @Test
    fun `am errors are detected even when exit code is zero`() {
        assertTrue(DexWindowControl.commandFailed(0, "Error: Unknown command: focus", ""))
        assertTrue(DexWindowControl.commandFailed(0, "", "cmd: Failure calling service activity: Failed transaction"))
        assertTrue(DexWindowControl.commandFailed(1, "ok", ""))
        assertFalse(DexWindowControl.commandFailed(0, "Starting: Intent { cmp=com.foo/.Main }", ""))
        assertFalse(
            DexWindowControl.commandFailed(
                0,
                "Warning: Activity not started, its current task has been brought to the front",
                "",
            ),
        )
    }

    @Test
    fun `own recents panel task id found on target display only`() {
        assertEquals(901, CarRecentsPanel.findOwnRecentsTaskId(dump, 137))
        assertEquals(-1, CarRecentsPanel.findOwnRecentsTaskId(dump, 0))
        assertEquals(-1, CarRecentsPanel.findOwnRecentsTaskId("Display #137 (activities from top to bottom):", 137))
    }

    @Test
    fun `launcher home task id ignores recents task and other displays`() {
        assertEquals(905, DexWindowControl.parseLauncherHomeTaskId(dump, 137))
        assertEquals(-1, DexWindowControl.parseLauncherHomeTaskId(dump, 0))
        val noHome = dump.replace(
            "  * Task{a6 #905 type=home I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=false mode=fullscreen}\n" +
                "    topResumedActivity=ActivityRecord{5 u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher t905}\n",
            "  * Task{a6 #905 type=standard I=com.example.app/.MainActivity U=0 visible=false mode=fullscreen}\n" +
                "    topResumedActivity=ActivityRecord{5 u0 com.example.app/.MainActivity t905}\n",
        )
        assertEquals(-1, DexWindowControl.parseLauncherHomeTaskId(noHome, 137))
    }

    @Test fun resolveActivityOutputExtractsLauncherComponent() {
        val out = """
            priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true
            com.baidu.BaiduMap/com.baidu.baidumaps.WelcomeScreen.Alias0
        """.trimIndent()
        assertEquals(
            "com.baidu.BaiduMap/com.baidu.baidumaps.WelcomeScreen.Alias0",
            DexWindowControl.parseResolveActivityComponent(out, "com.baidu.BaiduMap"),
        )
        assertNull(DexWindowControl.parseResolveActivityComponent("No activity found", "com.example.none"))
        assertNull(DexWindowControl.parseResolveActivityComponent("com.other/.MainActivity", "com.baidu.BaiduMap"))
    }

    @Test fun resolvedSwitchFallbackLaunchesFullscreenReorder() {
        assertEquals(
            "am start --display 9 --user 0 --windowingMode 1 -n 'com.baidu.BaiduMap/.MapsActivity' -f 0x00020000",
            DexWindowControl.reorderStartCommand(9, "com.baidu.BaiduMap/.MapsActivity"),
        )
    }

    @Test
    fun `recents top detection distinguishes own panel from fullscreen app and home`() {
        val dumpWithPanel = """
            Display #137 (activities from top to bottom):
              * Task{a2 #901 type=standard A=10437:io.github.q1029436821.dexcar U=0 visible=true mode=fullscreen}
                topResumedActivity=ActivityRecord{2 u0 io.github.q1029436821.dexcar/io.github.q1029436821.dexcar.carui.CarRecentsActivity t901}
              * Task{a1 #900 type=standard A=10395:com.baidu.BaiduMap U=0 visible=true mode=fullscreen}
                topResumedActivity=ActivityRecord{1 u0 com.baidu.BaiduMap/com.baidu.baidumaps.MapsActivity t900}
        """.trimIndent()
        val panelTop = DexWindowControl.parseTopTaskFromActivities(dumpWithPanel, 137)
        assertTrue(CarRecentsPanel.isRecentsTop(panelTop))
        val mapTop = DexWindowControl.parseTopTaskFromActivities(dump, 137)
        assertFalse(CarRecentsPanel.isRecentsTop(mapTop))
        assertFalse(CarRecentsPanel.isRecentsTop(null))
    }
}
