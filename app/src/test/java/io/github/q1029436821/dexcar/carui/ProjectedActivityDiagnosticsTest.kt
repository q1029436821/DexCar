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
}
