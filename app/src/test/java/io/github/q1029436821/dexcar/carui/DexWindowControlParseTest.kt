package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DexWindowControlParseTest {
    private val stackList = """
        RootTask id=7616 bounds=[0,0][1280,720] displayId=120 userId=0
          taskId=7616: com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher bounds=[0,0][1280,720] userId=0 visible=false topActivity=ComponentInfo{com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}
        RootTask id=7620 bounds=[0,0][1280,720] displayId=120 userId=0
          taskId=7620: com.netease.cloudmusic/com.netease.cloudmusic.activity.MainActivity bounds=[0,0][1280,656] userId=0 visible=true topActivity=ComponentInfo{com.netease.cloudmusic/com.netease.cloudmusic.activity.MainActivity}
        RootTask id=7621 bounds=[0,0][1440,3120] displayId=0 userId=0
          taskId=7621: com.ss.android.ugc.aweme/com.ss.android.ugc.aweme.splash.SplashActivity bounds=[0,0][1440,3120] userId=0 visible=true topActivity=ComponentInfo{com.ss.android.ugc.aweme/com.ss.android.ugc.aweme.splash.SplashActivity}
    """.trimIndent()

    @Test
    fun `top task prefers visible app over hidden launcher on same display`() {
        val task = DexWindowControl.parseTopTask(stackList, 120)
        assertEquals("com.netease.cloudmusic", task?.packageName)
        assertEquals(7620, task?.taskId)
        assertEquals(656, task?.bottom)
    }

    @Test
    fun `top package is the foreground app on requested display`() {
        assertEquals("com.netease.cloudmusic", DexWindowControl.parseTopPackage(stackList, 120))
        assertEquals("com.ss.android.ugc.aweme", DexWindowControl.parseTopPackage(stackList, 0))
        assertNull(DexWindowControl.parseTopPackage(stackList, 99))
    }

    @Test
    fun `visible launcher is recognized as desktop`() {
        val home = """
            RootTask id=7616 bounds=[0,0][1280,720] displayId=120 userId=0
              taskId=7616: com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher bounds=[0,0][1280,720] userId=0 visible=true topActivity=ComponentInfo{com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}
        """.trimIndent()
        val task = DexWindowControl.parseTopTask(home, 120)
        assertEquals("com.sec.android.app.launcher", task?.packageName)
        assertEquals("com.honeyspace.dexservice.SecondaryLauncher", task?.activity)
        assertTrue(DexWindowControl.isLauncherHome(task))
        assertFalse(DexWindowControl.isRecentsTask(task))
    }

    @Test
    fun `recents activity is distinguished from launcher home on same package`() {
        val stacks = """
            RootTask id=7704 bounds=[0,0][1280,720] displayId=120 userId=0 mActivityType=recents
              taskId=7704: com.sec.android.app.launcher/com.android.quickstep.RecentsActivity bounds=[0,0][1280,720] userId=0 visible=true topActivity=ComponentInfo{com.sec.android.app.launcher/com.android.quickstep.RecentsActivity}
            RootTask id=7616 bounds=[0,0][1280,720] displayId=120 userId=0
              taskId=7616: com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher bounds=[0,0][1280,720] userId=0 visible=false topActivity=ComponentInfo{com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}
        """.trimIndent()
        val task = DexWindowControl.parseTopTask(stacks, 120)
        assertEquals(7704, task?.taskId)
        assertEquals("com.android.quickstep.RecentsActivity", task?.activity)
        assertTrue(DexWindowControl.isRecentsTask(task))
        assertFalse(DexWindowControl.isLauncherHome(task))
    }

    @Test
    fun `taskbar height rejects 180px extension window and keeps real 60px bar`() {
        val dump = """
            Window #1 Window{abc u0 Taskbar/Window}: mFrame=[0,540][1280,720]
              Frame=[0,540][1280,720]
            Window #2 Window{def u0 TaskbarWindow/Window}: frame=[0,0][1280,180]
            Window #3 Window{ghi u0 Taskbar/Window}: frame=[0,660][1280,720]
        """.trimIndent()
        // estimate = 56dp * 180dpi / 160 = 63px; 180px (25% of 720) is rejected, 60px accepted.
        assertEquals(60, DexWindowControl.parseTaskbarHeight(dump, 1280, 720, 63))
        val onlyBad = "Window #2 Window{def u0 TaskbarWindow/Window}: frame=[0,0][1280,180]"
        assertNull(DexWindowControl.parseTaskbarHeight(onlyBad, 1280, 720, 63))
    }

    @Test
    fun `app task includes activity name for wallpaper state changes`() {
        val task = DexWindowControl.parseTopTask(stackList, 120)
        assertEquals("com.netease.cloudmusic.activity.MainActivity", task?.activity)
        assertFalse(DexWindowControl.isRecentsTask(task))
    }
}
