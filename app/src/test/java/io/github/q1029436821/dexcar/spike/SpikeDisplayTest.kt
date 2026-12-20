package io.github.q1029436821.dexcar.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpikeDisplayTest {
    @Test fun homeKeepsAnAcceptedIndependentDisplayGroup() {
        assertTrue(SpikeShell.hasHomeDisplayIsolation("OK id=211 flags=0x5c4b package=com.android.shell"))
        assertTrue(SpikeShell.hasHomeDisplayIsolation("OK id=212 flags=0x4c4b package=com.android.shell"))
    }

    @Test fun aRejectedOrMerelyTrustedGroupDoesNotBlockPrivateHome() {
        assertFalse(SpikeShell.hasHomeDisplayIsolation("OK id=213 flags=0x444b package=com.android.shell rejected=[0x5c4b=denied]"))
        assertFalse(SpikeShell.hasHomeDisplayIsolation("OK id=4063 flags=0x404b rejected=[0x5c4b=denied]"))
        assertFalse(SpikeShell.hasHomeDisplayIsolation("ERR flags=0x5c4b"))
    }
    @Test fun hostComponentLaunchIsForcedFullscreen() {
        assertEquals(
            "am start -n 'io.github.q1029436821.dexcar/.carui.CarRecentsActivity' " +
                "--display 8 --user 0 --windowingMode 1",
            SpikeDisplay.componentLaunchCommand(8, "io.github.q1029436821.dexcar/.carui.CarRecentsActivity"),
        )
        assertTrue(
            SpikeDisplay.componentLaunchCommand(8, "io.github.q1029436821.dexcar/.ui.MainActivity", clearTask = true)
                .contains("--activity-clear-task -n 'io.github.q1029436821.dexcar/.ui.MainActivity' --display 8 --user 0 --windowingMode 1"),
        )
    }

    @Test fun projectionLaunchUsesTheDesktopActionAndCategory() {
        assertEquals(
            "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                "-n 'com.example.reader/.LaunchAlias' --display 8 --user 0",
            SpikeDisplay.launcherCommand(8, "com.example.reader/.LaunchAlias"),
        )
        assertEquals(
            "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                "-n 'com.example.reader/.LaunchAlias' --display 8 --user 0 --windowingMode 5",
            SpikeDisplay.launcherCommand(8, "com.example.reader/.LaunchAlias", freeform = true),
        )
    }
}
