package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertEquals(
            "com.sec.android.app.launcher",
            DexWindowControl.parseTopTask(home, 120)?.packageName,
        )
    }
}
