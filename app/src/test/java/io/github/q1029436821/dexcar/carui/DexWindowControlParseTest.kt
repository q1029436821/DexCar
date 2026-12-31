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
            Window #0 Window{aaa u0 StatusBar}:
              mDisplayId=0
              mFrame=[0,0][1280,180]
              frame=[0,0][1280,180]
            Window #1 Window{abc u0 Taskbar/Window}:
              mDisplayId=120
              mFrame=[0,540][1280,720]
              frame=[0,540][1280,720]
            Window #2 Window{def u0 TaskbarWindow/Window}:
              mDisplayId=120
              mFrame=[0,0][1280,180]
              frame=[0,0][1280,180]
            Window #3 Window{ghi u0 Taskbar/Window}:
              mDisplayId=120
              mFrame=[0,660][1280,720]
              frame=[0,660][1280,720]
        """.trimIndent()
        // estimate = 56dp * 180dpi / 160 = 63px; 180px (25% of 720) is rejected, 60px accepted.
        // Phone display 0's 180px bottom bar must never be considered for display 120.
        assertEquals(60, DexWindowControl.parseTaskbarHeight(dump, 120, 1280, 720, 63))
        val onlyBad = """
            Window #2 Window{def u0 TaskbarWindow/Window}:
              mDisplayId=120
              frame=[0,0][1280,180]
        """.trimIndent()
        assertNull(DexWindowControl.parseTaskbarHeight(onlyBad, 120, 1280, 720, 63))
    }

    @Test
    fun `taskbar height accepts real android 16 DexTaskbarWindow Frames line`() {
        val dump = """
            Window #0 Window{1fa0a19 u0 DexTaskbarWindow}:
              mDisplayId=137 mSession=Session{d5c8f96 5202:u0a10142} mClient=android.os.BinderProxy@f90b563
              mAttrs={(0,0)(fillx56) gr=BOTTOM CENTER_VERTICAL sim={adjust=nothing} layoutInDisplayCutoutMode=always ty=NAVIGATION_BAR_PANEL fmt=TRANSLUCENT
              mViewVisibility=0x0 mHaveFrame=true mObscured=false
              mGivenContentInsets=[0,0][0,0] mGivenVisibleInsets=[0,0][0,0]
              Frames: parent=[0,0][1920,1080] display=[0,0][1920,1080] frame=[0,1024][1920,1080] last=[0,1024][1920,1080] insetsChanged=false
            Window #1 Window{aa u0 SecondaryLauncher}:
              mDisplayId=137
              frame=[0,0][1920,1080]
        """.trimIndent()
        // 1080p 下 56dp 估算为 94px，但真实帧仅 56px 且旧解析必须能识别 Frames: 行。
        assertEquals(56, DexWindowControl.parseTaskbarHeight(dump, 137, 1920, 1080, 94))
    }

    @Test
    fun `taskbar height accepts fixed 56px bar on high density display`() {
        val dump = """
            Window #0 Window{1fa0a19 u0 DexTaskbarWindow}:
              mDisplayId=137
              mAttrs={(0,0)(fillx56) gr=BOTTOM CENTER_VERTICAL ty=NAVIGATION_BAR_PANEL
              Frames: parent=[0,0][2560,1440] display=[0,0][2560,1440] frame=[0,1384][2560,1440] last=[0,1384][2560,1440] insetsChanged=false
        """.trimIndent()
        // 1440p 360dpi 时 56dp 估算 126px；真实 DeX 任务栏仍可能是 56px，不能被下界过滤。
        assertEquals(56, DexWindowControl.parseTaskbarHeight(dump, 137, 2560, 1440, 126))
    }

    @Test
    fun `taskbar height ignores another display even when it matches bottom geometry`() {
        val dump = """
            Window #9 Window{fff u0 Taskbar/Window}:
              mDisplayId=130
              frame=[0,660][1280,720]
        """.trimIndent()
        assertNull(DexWindowControl.parseTaskbarHeight(dump, 120, 1280, 720, 63))
    }

    @Test
    fun `app task includes activity name for wallpaper state changes`() {
        val task = DexWindowControl.parseTopTask(stackList, 120)
        assertEquals("com.netease.cloudmusic.activity.MainActivity", task?.activity)
        assertFalse(DexWindowControl.isRecentsTask(task))
    }

    private val filteredActivityDump = """
        Display #137 (activities from top to bottom):
          * Task{d12cc8e #7735 type=standard I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=true visibleRequested=false mode=fullscreen translucent=false sz=1}
            topResumedActivity=ActivityRecord{167796307 u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher t7735}
              mLastReportedActivityWindowInfo=ActivityWindowInfo{isEmbedded=false, taskBounds=Rect(0, 0 - 1920, 1080), taskFragmentBounds=Rect(0, 0 - 1920, 1080)}
        Display #0 (activities from top to bottom):
          * Task{ba1b774 #7734 type=standard A=10437:io.github.q1029436821.dexcar U=0 visible=true visibleRequested=false mode=fullscreen translucent=false sz=1}
            mLastReportedActivityWindowInfo=ActivityWindowInfo{isEmbedded=false, taskBounds=Rect(0, 0 - 1440, 3120), taskFragmentBounds=Rect(0, 0 - 1440, 3120)}
    """.trimIndent()

    @Test
    fun `android 16 filtered activity dump parses top task with activity and bounds`() {
        val task = DexWindowControl.parseTopTaskFromActivities(filteredActivityDump, 137)
        assertEquals(7735, task?.taskId)
        assertEquals("com.sec.android.app.launcher", task?.packageName)
        assertEquals("com.honeyspace.dexservice.SecondaryLauncher", task?.activity)
        assertEquals(1920, task?.right)
        assertEquals(1080, task?.bottom)
        assertTrue(DexWindowControl.isLauncherHome(task))
        assertNull(DexWindowControl.parseTopTaskFromActivities(filteredActivityDump, 999))
    }

    @Test
    fun `android 16 filtered dump prefers first visible app over hidden launcher`() {
        val dump = """
            Display #137 (activities from top to bottom):
              * Task{aaa #7735 type=standard I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=false visibleRequested=false mode=fullscreen translucent=false sz=1}
                topResumedActivity=ActivityRecord{1 u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher t7735}
                taskBounds=Rect(0, 0 - 1920, 1080)
              * Task{bbb #7740 type=standard I=com.netease.cloudmusic/.activity.MainActivity U=0 visible=true visibleRequested=false mode=fullscreen translucent=false sz=1}
                topResumedActivity=ActivityRecord{2 u0 com.netease.cloudmusic/com.netease.cloudmusic.activity.MainActivity t7740}
                taskBounds=Rect(0, 0 - 1920, 1080)
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 137)
        assertEquals(7740, task?.taskId)
        assertEquals("com.netease.cloudmusic", task?.packageName)
        assertEquals("com.netease.cloudmusic.activity.MainActivity", task?.activity)
        assertEquals(1080, task?.bottom)
        assertFalse(DexWindowControl.isLauncherHome(task))
    }

    @Test
    fun `task mBounds overrides stale reported bounds and parses window mode`() {
        val dump = """
            Display #137 (activities from top to bottom):
              * Task{7824574 #7707 type=standard A=10340:com.tencent.mm U=0 visible=true visibleRequested=false mode=freeform translucent=false sz=1}
                mBounds=Rect(0, 0 - 1920, 1024)
                isAlwaysOnTop
                topResumedActivity=ActivityRecord{24283463 u0 com.tencent.mm/.ui.LauncherUI t7707}
                  mLastReportedActivityWindowInfo=ActivityWindowInfo{isEmbedded=false, taskBounds=Rect(108, 843 - 1332, 2403), taskFragmentBounds=Rect(108, 843 - 1332, 2403)}
              * Task{d12cc8e #7735 type=standard I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=true mode=fullscreen}
                mBounds=Rect(0, 0 - 1920, 1080)
                topResumedActivity=ActivityRecord{1 u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher t7735}
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 137)
        assertEquals("com.tencent.mm", task?.packageName)
        assertEquals(1920, task?.right)
        assertEquals(1024, task?.bottom)
        assertEquals("freeform", task?.mode)

        val launcherDump = """
            Display #137 (activities from top to bottom):
              * Task{d12cc8e #7735 type=standard I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=true mode=fullscreen}
                mBounds=Rect(0, 0 - 1920, 1080)
                topResumedActivity=ActivityRecord{1 u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher t7735}
        """.trimIndent()
        val home = DexWindowControl.parseTopTaskFromActivities(launcherDump, 137)
        assertEquals("fullscreen", home?.mode)
        assertTrue(DexWindowControl.isLauncherHome(home))
    }

    @Test
    fun `am stack list failure output yields no task`() {
        val failed = "cmd: Failure calling service activity: Failed transaction (2147483646)"
        assertNull(DexWindowControl.parseTopTaskFromActivities(failed, 137))
        assertNull(DexWindowControl.parseTopTask(failed, 137))
    }

    @Test
    fun `activity supervisor duplicate hierarchy after marker is ignored`() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Task{app #7734 type=standard A=10437:io.github.q1029436821.dexcar U=0 visible=true mode=fullscreen}
                mLastReportedActivityWindowInfo=ActivityWindowInfo{isEmbedded=false, taskBounds=Rect(0, 0 - 1440, 3120)}
            Display #137 (activities from top to bottom):
              * Task{home #7735 type=standard I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=true mode=fullscreen}
                topResumedActivity=ActivityRecord{1 u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher t7735}
                taskBounds=Rect(0, 0 - 1920, 1080)
            ActivityTaskSupervisor state:
              Display: mDisplayId=137
              * Task{home #7735 type=standard I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=true mode=fullscreen}
                taskBounds=Rect(0, 0 - 1920, 1080)
        """.trimIndent()
        val phone = DexWindowControl.parseTopTaskFromActivities(dump, 0)
        assertEquals("io.github.q1029436821.dexcar", phone?.packageName)
        assertEquals(7734, phone?.taskId)
        val dex = DexWindowControl.parseTopTaskFromActivities(dump, 137)
        assertEquals(DexWindowControl.LAUNCHER_PACKAGE, dex?.packageName)
        assertEquals("com.honeyspace.dexservice.SecondaryLauncher", dex?.activity)
        assertEquals(1080, dex?.bottom)
    }

    @Test
    fun `overlay Desk container with multiple visible freeform tasks picks top child`() {
        val dump = """
            Display #9 (activities from top to bottom):
              * Task{a59321c #7775 name=Desk type=undefined U=0 visible=true visibleRequested=true mode=freeform translucent=true sz=2}
                mCreatedByOrganizer=true
                * Task{2918327 #7778 type=standard A=10386:com.ss.android.ugc.aweme U=0 rootTaskId=7775 visible=true visibleRequested=true mode=freeform translucent=false sz=1}
                  mBounds=Rect(0, 0 - 1280, 664)
                  topResumedActivity=ActivityRecord{55801921 u0 com.ss.android.ugc.aweme/.splash.SplashActivity t7778}
                * Task{e580c28 #7777 type=standard A=10340:com.tencent.mm U=0 rootTaskId=7775 visible=true visibleRequested=true mode=freeform translucent=false sz=1}
                  mBounds=Rect(29, 29 - 1165, 635)
                  topResumedActivity=ActivityRecord{241870908 u0 com.tencent.mm/.ui.LauncherUI t7777}
              * Task{3cb10b6 #7773 type=home U=0 visible=true visibleRequested=true mode=fullscreen translucent=false sz=1}
                * Task{170fff2 #7774 type=home I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 rootTaskId=7773 visible=true visibleRequested=true mode=fullscreen translucent=false sz=1}
                  mBounds=Rect(0, 0 - 1280, 720)
                  topResumedActivity=ActivityRecord{83329166 u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher t7774}
        """.trimIndent()
        val snapshot = DexWindowControl.parseTaskSnapshotFromActivities(dump, 9)
        val task = snapshot.top
        assertEquals(7778, task?.taskId)
        assertEquals("com.ss.android.ugc.aweme", task?.packageName)
        assertEquals("freeform", task?.mode)
        assertEquals(1280, task?.right)
        assertEquals(664, task?.bottom)
        assertFalse(DexWindowControl.isLauncherHome(task))
        // 第二个仍可见的自由窗口也必须保留，并且顺序按 Z 序（顶层在前）。
        assertEquals(listOf(7778, 7777), snapshot.visibleFreeforms.map { it.taskId })
        assertEquals(listOf(1280, 1165), snapshot.visibleFreeforms.map { it.right })
        assertEquals(listOf(664, 635), snapshot.visibleFreeforms.map { it.bottom })
    }

    @Test
    fun `package token does not match longer package prefix`() {
        val line = "* Task{abc #9 type=standard A=10340:com.ss.android.ugc.aweme.lite U=0 visible=true mode=freeform}"
        assertFalse(DexWindowControl.containsPackageToken(line, "com.ss.android.ugc.aweme"))
        assertTrue(DexWindowControl.containsPackageToken(line, "com.ss.android.ugc.aweme.lite"))
        val exact = "topResumedActivity=ActivityRecord{1 u0 com.tencent.mm/.ui.LauncherUI t7707}"
        assertTrue(DexWindowControl.containsPackageToken(exact, "com.tencent.mm"))
        assertFalse(DexWindowControl.containsPackageToken(exact, "com.tencent"))
    }
    @Test
    fun `visible launcher before visible app still resolves foreground app`() {
        val dump = """
            Display #121 (activities from top to bottom):
              * Task{a1 #10 type=home I=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher U=0 visible=true mode=fullscreen}
                mBounds=Rect(0, 0 - 1280, 720)
                topResumedActivity=ActivityRecord{1 u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher t10}
              * Task{b2 #11 type=standard A=10001:com.netease.cloudmusic U=0 visible=true mode=freeform}
                mBounds=Rect(29, 29 - 1165, 635)
                topResumedActivity=ActivityRecord{2 u0 com.netease.cloudmusic/.activity.MainActivity t11}
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 121)
        assertEquals("com.netease.cloudmusic", task?.packageName)
        assertEquals(11, task?.taskId)
    }

    @Test
    fun `visible recents overlay outranks visible app behind it`() {
        val dump = """
            Display #121 (activities from top to bottom):
              * Task{c3 #20 type=home A=100:com.sec.android.app.launcher U=0 visible=true mode=fullscreen}
                topResumedActivity=ActivityRecord{3 u0 com.sec.android.app.launcher/com.android.launcher3.RecentsActivity t20}
              * Task{b2 #11 type=standard A=10001:com.netease.cloudmusic U=0 visible=true mode=freeform}
                topResumedActivity=ActivityRecord{2 u0 com.netease.cloudmusic/.activity.MainActivity t11}
        """.trimIndent()
        val task = DexWindowControl.parseTopTaskFromActivities(dump, 121)
        assertEquals(20, task?.taskId)
        assertTrue(DexWindowControl.isRecentsTask(task))
    }
}
