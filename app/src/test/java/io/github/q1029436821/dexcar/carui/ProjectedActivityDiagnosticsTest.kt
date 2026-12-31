package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectedActivityDiagnosticsTest {
    @Test fun describesVisibleWindowAboveHomeOnOnlyTheProjectedDisplay() {
        val windows = """
            Window #0 Window{aaa u0 com.example.phone/.Home}:
              mDisplayId=0
              isVisible=true
            Window #1 Window{bbb u0 InputMethod}:
              mDisplayId=37
              isVisible=false
            Window #2 Window{ccc u0 KeyguardPresentation}:
              mDisplayId=37
              mOwnerUid=1000 showForAllUsers=true package=com.android.systemui appop=NONE
              mAttrs={(0,0)(fillxfill) ty=KEYGUARD_DIALOG}
              isVisible=true
            Window #3 Window{ddd u0 io.github.q1029436821.dexcar/.carui.CarHomeActivity}:
              mDisplayId=37
              isVisible=true
            Window #4 Window{eee u0 com.autonavi.minimap/.activity.UcarMapActivity}:
              mDisplayId=38
              mOwnerUid=1001 package=com.autonavi.minimap
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
              isVisible=true
        """.trimIndent()
        assertEquals("topWindow=KeyguardPresentation owner=com.android.systemui type=KEYGUARD_DIALOG",
            ProjectedActivityDiagnostics.describeWindow(windows, 37))
        assertEquals("topWindow=unknown", ProjectedActivityDiagnostics.describeWindow(windows, 3))
        assertEquals("topWindow=com.autonavi.minimap/.activity.UcarMapActivity owner=com.autonavi.minimap type=BASE_APPLICATION",
            ProjectedActivityDiagnostics.describeWindow(windows, 38))
    }

    @Test fun identifiesOrdinaryWindowsWithoutExportingFreeFormTitles() {
        val window = """
            Window #0 Window{abc u0 Private message text}:
              mDisplayId=4
              mOwnerUid=1000 showForAllUsers=true package=com.example.app appop=NONE
              mAttrs={(0,0)(fillxfill) ty=APPLICATION}
              isVisible=true
        """.trimIndent()
        assertEquals("topWindow=unnamed owner=com.example.app type=APPLICATION",
            ProjectedActivityDiagnostics.describeWindow(window, 4))
        assertEquals("topWindow=com.example.app/.Home owner=com.example.app type=APPLICATION",
            ProjectedActivityDiagnostics.describeWindow(window.replace("Private message text", "com.example.app/.Home"), 4))
        assertEquals("topWindow=unknown", ProjectedActivityDiagnostics.describeWindow(window.substringBefore("isVisible="), 4))
    }

    @Test fun describesTopActivityAndItsVisibilityOnOnlyTheRequestedDisplay() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Task{aaaa visible=true}
                * Hist #0: ActivityRecord{aaaa u0 com.example.phone/.Home t1}
                  nowVisible=true mVisibleRequested=true
            Display #3420 (activities from top to bottom):
              * Task{bbbb visible=false}
                * Hist #1: ActivityRecord{bbbb u0 io.github.q1029436821.dexcar/.CarHome t2}
                  nowVisible=false mVisibleRequested=false
                * Hist #0: ActivityRecord{cccc u0 com.example.previous/.Page t2}
                  nowVisible=true mVisibleRequested=true
        """.trimIndent()
        assertEquals(
            "topActivity=io.github.q1029436821.dexcar/.CarHome nowVisible=false visibleRequested=false",
            ProjectedActivityDiagnostics.describe(dump, 3420),
        )
        assertEquals("topActivity=unknown visibility=unknown", ProjectedActivityDiagnostics.describe(dump, 12))
    }

    @Test fun detectsNotificationShadeOnTheProjectedDisplayOnly() {
        val windows = """
            Window #0 Window{aaa u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}:
              mDisplayId=120
              mOwnerUid=1001 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
              isVisible=true
            Window #1 Window{bbb u0 NotificationShade}:
              mDisplayId=120
              mOwnerUid=1000 showForAllUsers=true package=com.android.systemui
              mAttrs={(0,0)(fillxfill) ty=NOTIFICATION_SHADE}
              isVisible=true
            Window #2 Window{ccc u0 NotificationShade}:
              mDisplayId=0
              mOwnerUid=1000 showForAllUsers=true package=com.android.systemui
              mAttrs={(0,0)(fillxfill) ty=NOTIFICATION_SHADE}
              isVisible=false
        """.trimIndent()
        assertTrue(ProjectedActivityDiagnostics.hasVisibleNotificationShade(windows, 120))
        assertFalse(ProjectedActivityDiagnostics.hasVisibleNotificationShade(windows, 0))
        assertFalse(ProjectedActivityDiagnostics.hasVisibleNotificationShade(windows, 37))
        // 仅桌面窗口可见时不应误判成通知栏。
        val homeOnly = windows.substringBefore("Window #1")
        assertFalse(ProjectedActivityDiagnostics.hasVisibleNotificationShade(homeOnly, 120))
    }

    @Test fun truncatedWindowDumpDoesNotReportLowerWindowsAsVisible() {
        val windows = """
            Window #0 Window{bbb u0 NotificationShade}:
              mDisplayId=120
              isVisible=false
            Window #1 Window{ccc u0 NotificationShade}:
              mDisplayId=120
        """.trimIndent()
        assertFalse(ProjectedActivityDiagnostics.hasVisibleNotificationShade(windows, 120))
    }

    @Test fun detectsDexTaskSwitcherPanelWithoutTreatingTaskbarAsOverlay() {
        val windows = """
            Window #0 Window{aaa u0 Task Switcher}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillxfill) ty=SYSTEM_DIALOG}
              isVisible=true
            Window #1 Window{bbb u0 DexTaskbarWindow}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillx56) ty=NAVIGATION_BAR_PANEL}
              isVisible=true
            Window #2 Window{ccc u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
              isVisible=true
            Window #3 Window{ddd u0 NotificationShade}:
              mDisplayId=0
              mOwnerUid=1000 package=com.android.systemui
              mAttrs={(0,0)(fillxfill) ty=NOTIFICATION_SHADE}
              isVisible=true
        """.trimIndent()
        val state = ProjectedActivityDiagnostics.overlayState(windows, 137)
        assertTrue(state.taskSwitcher)
        assertFalse(state.notificationShade)
        assertTrue(ProjectedActivityDiagnostics.hasVisibleTaskSwitcher(windows, 137))
        // 手机主屏的 NotificationShade 不能算到副屏。
        assertFalse(ProjectedActivityDiagnostics.overlayState(windows, 0).taskSwitcher)
        // 只保留任务栏 + 桌面 Activity 时不是任何覆盖面板。
        val desktopOnly = windows.substringAfter("Window #1").substringBefore("Window #3")
        val clean = ProjectedActivityDiagnostics.overlayState(desktopOnly, 137)
        assertFalse(clean.taskSwitcher)
        assertFalse(clean.notificationShade)
        assertTrue(clean.desktopInFront == true)
    }

    @Test fun topApplicationWindowOverLauncherMarksDesktopBehind() {
        // 锁屏/多窗口后即使 activity 任务栈还标着旧自由窗口 visible=true，
        // 窗口 Z 序最上面的 BASE_APPLICATION 是应用时桌面不算在前。
        val windows = """
            Window #0 Window{aaa u0 DexTaskbarWindow}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillx56) ty=NAVIGATION_BAR_PANEL}
              isVisible=true
            Window #1 Window{bbb u0 com.tencent.mm/.ui.LauncherUI}:
              mDisplayId=137
              mOwnerUid=10340 package=com.tencent.mm
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
              isVisible=true
            Window #2 Window{ccc u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
              isVisible=true
        """.trimIndent()
        val state = ProjectedActivityDiagnostics.overlayState(windows, 137)
        assertFalse(state.taskSwitcher)
        assertFalse(state.notificationShade)
        assertFalse(state.desktopInFront == true)
    }

    @Test fun launcherAboveVisibleFreeformWindowMarksDesktopInFront() {
        // 点 HOME 后桌面已切到最前，但旧自由窗口任务仍 visible=true 且窗口还在下方：
        // Activity 任务栈优先返回可见应用会误判，必须由窗口 Z 序确认桌面真的在前。
        val windows = """
            Window #0 Window{aaa u0 DexTaskbarWindow}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillx56) ty=NAVIGATION_BAR_PANEL}
              isVisible=true
            Window #1 Window{ccc u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
              isVisible=true
            Window #2 Window{bbb u0 com.baidu.naviauto/com.baidu.naviauto.MapsActivity}:
              mDisplayId=137
              mOwnerUid=10234 package=com.baidu.naviauto
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
              isVisible=true
        """.trimIndent()
        val state = ProjectedActivityDiagnostics.overlayState(windows, 137)
        assertTrue(state.desktopInFront == true)
    }

    @Test fun detectsLauncherDexNotificationPotPanelOnProjectedDisplay() {
        val windows = """
            Window #0 Window{eee u0 com.honeyspace.ui.honeypots.dexpanel.notification.presentation.NotificationPanelPot}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillxfill) ty=STATUS_BAR_PANEL}
              isVisible=true
            Window #1 Window{bbb u0 DexTaskbarWindow}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillx56) ty=NAVIGATION_BAR_PANEL}
              isVisible=true
        """.trimIndent()
        val state = ProjectedActivityDiagnostics.overlayState(windows, 137)
        assertFalse(state.taskSwitcher)
        assertTrue(state.notificationShade)
        assertTrue(ProjectedActivityDiagnostics.hasVisibleNotificationShade(windows, 137))
        assertFalse(ProjectedActivityDiagnostics.hasVisibleNotificationShade(windows, 120))
    }

    @Test fun detectsSystemUiOwnedDexPanelPotAsNotificationShade() {
        val windows = """
            Window #0 Window{fff u0 com.honeyspace.ui.honeypots.dexpanel.NotificationPanelPot}:
              mDisplayId=137
              mOwnerUid=1000 package=com.android.systemui
              mAttrs={(0,0)(fillxfill) ty=STATUS_BAR_PANEL}
              isVisible=true
            Window #1 Window{bbb u0 DexTaskbarWindow}:
              mDisplayId=137
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillx56) ty=NAVIGATION_BAR_PANEL}
              isVisible=true
        """.trimIndent()
        val state = ProjectedActivityDiagnostics.overlayState(windows, 137)
        assertFalse(state.taskSwitcher)
        assertTrue(state.notificationShade)
    }

    @Test fun detectsObfuscatedLauncherPotWindowsAsNotificationShade() {
        // 真机（One UI 8 / Android 16）过滤后的窗口列表原文：通知面板是 launcher 的 m5.O，
        // 任务栏时钟弹出的日历小弹层是 V4.c —— 类名被 R8 混淆且随进程变化，ty 都是 KEYGUARD_DIALOG。
        val windows = """
              Window #1 Window{1c775a9 u0 DexTaskbarWindow}:
                mDisplayId=77 mSession=Session{155783a 4394:u0a10142}
                mOwnerUid=10142 showForAllUsers=true package=com.sec.android.app.launcher appop=NONE
                mAttrs={(0,0)(fillx56) gr=BOTTOM CENTER sim={adjust=resize} ty=NAVIGATION_BAR_PANEL fmt=TRANSLUCENT
                isVisible=true
              Window #2 Window{6d360ec u0 NavigationBar77}:
                mDisplayId=77 mSession=Session{6c337c2 22712:u0a10043}
                mOwnerUid=1000 package=com.android.systemui appop=NONE
                mAttrs={(0,0)(fillxfill) ty=NAVIGATION_BAR}
                isVisible=true
              Window #3 Window{c2d8517 u0 m5.O}:
                mDisplayId=77 mSession=Session{155783a 4394:u0a10142} mClient=android.os.BinderProxy@3384596
                mOwnerUid=10142 showForAllUsers=true package=com.sec.android.app.launcher appop=NONE
                mAttrs={(16,12)(wrapxwrap) gr=BOTTOM RIGHT CENTER sim={adjust=resize} ty=KEYGUARD_DIALOG fmt=TRANSLUCENT
                mViewVisibility=0x0 mHaveFrame=true mObscured=false
                isVisible=true
              Window #4 Window{1c19f4d u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}:
                mDisplayId=77 mSession=Session{155783a 4394:u0a10142}
                mOwnerUid=10142 showForAllUsers=true package=com.sec.android.app.launcher appop=NONE
                mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
                isVisible=true
              Window #5 Window{74e6a33 u0 V4.c}:
                mDisplayId=77 mSession=Session{155783a 4394:u0a10142}
                mOwnerUid=10142 package=com.sec.android.app.launcher
                mAttrs={(16,12)(wrapxwrap) gr=BOTTOM RIGHT CENTER ty=KEYGUARD_DIALOG fmt=TRANSLUCENT
                isVisible=true
        """.trimIndent()
        val state = ProjectedActivityDiagnostics.overlayState(windows, 77)
        assertTrue(state.notificationShade)
        assertFalse(state.taskSwitcher)
        assertTrue(ProjectedActivityDiagnostics.hasVisibleNotificationShade(windows, 77))
        // 其它副屏/手机主屏不受影响。
        assertFalse(ProjectedActivityDiagnostics.hasVisibleNotificationShade(windows, 0))
        // 只剩任务栏 + 系统导航条 + 桌面（Pot 收起）时不是任何覆盖面板。
        val desktopOnly = """
              Window #1 Window{1c775a9 u0 DexTaskbarWindow}:
                mDisplayId=77 mSession=Session{155783a 4394:u0a10142}
                mOwnerUid=10142 showForAllUsers=true package=com.sec.android.app.launcher appop=NONE
                mAttrs={(0,0)(fillx56) gr=BOTTOM CENTER sim={adjust=resize} ty=NAVIGATION_BAR_PANEL fmt=TRANSLUCENT
                isVisible=true
              Window #2 Window{6d360ec u0 NavigationBar77}:
                mDisplayId=77 mSession=Session{6c337c2 22712:u0a10043}
                mOwnerUid=1000 package=com.android.systemui appop=NONE
                mAttrs={(0,0)(fillxfill) ty=NAVIGATION_BAR}
                isVisible=true
              Window #4 Window{1c19f4d u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}:
                mDisplayId=77 mSession=Session{155783a 4394:u0a10142}
                mOwnerUid=10142 showForAllUsers=true package=com.sec.android.app.launcher appop=NONE
                mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
                isVisible=true
        """.trimIndent()
        val clean = ProjectedActivityDiagnostics.overlayState(desktopOnly, 77)
        assertFalse(clean.taskSwitcher)
        assertFalse(clean.notificationShade)
    }

    @Test fun ignoresLauncherKeyguardDialogWithComponentTitle() {
        // 防御：launcher 自己的组件名窗口（带斜杠的完整组件名）不是 Pot 面板，不能被误判成通知面板。
        val windows = """
            Window #0 Window{aaa u0 com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher}:
              mDisplayId=77
              mOwnerUid=10142 package=com.sec.android.app.launcher
              mAttrs={(0,0)(fillxfill) ty=KEYGUARD_DIALOG}
              isVisible=true
        """.trimIndent()
        val state = ProjectedActivityDiagnostics.overlayState(windows, 77)
        assertFalse(state.notificationShade)
        assertFalse(state.taskSwitcher)
    }

    @Test fun systemUiKeyguardDialogIsNotMistakenForDexPanel() {
        // 手机锁屏/系统级 Keyguard 对话框是 systemui 的窗口，不算 DeX 通知面板。
        val windows = """
            Window #0 Window{bee u0 Bouncer}:
              mDisplayId=77
              mOwnerUid=1000 package=com.android.systemui
              mAttrs={(0,0)(fillx0) ty=KEYGUARD_DIALOG}
              isVisible=true
        """.trimIndent()
        val state = ProjectedActivityDiagnostics.overlayState(windows, 77)
        assertFalse(state.notificationShade)
        assertFalse(state.taskSwitcher)
    }

    @Test fun detectsVisibleNativeNavigationBarPanelOnTargetDisplayOnly() {
        val windows = """
            Window #0 Window{aaa u0 DexCarLockTaskbar}:
              mDisplayId=6
              mOwnerUid=10300 package=io.github.q1029436821.dexcar
              mAttrs={(0,664)(fillx56) ty=PRESENTATION}
              isVisible=true
            Window #1 Window{bbb u0 Taskbar}:
              mDisplayId=6
              mOwnerUid=10100 package=com.sec.android.app.launcher
              mAttrs={(0,664)(fillx56) ty=NAVIGATION_BAR_PANEL}
              isVisible=true
            Window #2 Window{ccc u0 Taskbar}:
              mDisplayId=9
              mOwnerUid=10100 package=com.sec.android.app.launcher
              mAttrs={(0,664)(fillx56) ty=NAVIGATION_BAR_PANEL}
              isVisible=false
        """.trimIndent()
        assertTrue(ProjectedActivityDiagnostics.hasVisibleNativeNavigationBar(windows, 6))
        assertFalse(ProjectedActivityDiagnostics.hasVisibleNativeNavigationBar(windows, 9))
    }
}
