package sgnv.anubis.app.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import sgnv.anubis.app.R
import sgnv.anubis.app.data.model.AppGroup

class ShortcutLaunchTest {
    private var group: AppGroup? = null
    private var enabled: Boolean? = true
    private var directLaunches = 0
    private val managedLaunches = mutableListOf<AppGroup>()

    private fun launch(
        url: Boolean = false,
        success: Boolean = true,
        awaitShizuku: suspend () -> Int? = { error("Unexpected Shizuku request") },
    ) = runBlocking {
        launchShortcut(
            isUrlLaunch = url,
            enabled = { enabled },
            currentGroup = { group },
            awaitShizuku = awaitShizuku,
            launchDirect = { directLaunches++; success },
            launchManaged = { managedLaunches.add(it) },
        )
    }

    @Test fun everyUnmanagedLaunchShowsNoticeWithoutShizukuOrVpn() {
        repeat(2) { assertEquals(R.string.shortcut_rules_inactive, launch()) }
        assertEquals(2, directLaunches)
        assertTrue(managedLaunches.isEmpty())
        assertEquals(R.string.shortcut_launch_failed, launch(success = false))
    }

    @Test fun urlDisabledAndMissingPackagesNeverLaunchDirectly() {
        assertEquals(R.string.shortcut_app_not_managed, launch(url = true))
        enabled = false
        assertEquals(R.string.shortcut_app_disabled, launch())
        enabled = null
        assertEquals(R.string.shortcut_app_not_installed, launch())
        assertEquals(0, directLaunches)
        assertTrue(managedLaunches.isEmpty())
    }

    @Test fun assignmentChangesWhileWaitingAndCanBeRestored() {
        group = AppGroup.LOCAL
        assertEquals(R.string.shortcut_rules_inactive, launch { group = null; null })
        group = AppGroup.VPN_ONLY
        enabled = false
        for (newGroup in AppGroup.entries) {
            assertNull(launch { group = newGroup; null })
        }
        assertEquals(AppGroup.entries, managedLaunches)
        assertEquals(1, directLaunches)
    }

    @Test fun shizukuErrorNeverBypassesManagedRules() {
        for (current in AppGroup.entries) {
            group = current
            assertEquals(123, launch { 123 })
        }
        assertTrue(managedLaunches.isEmpty())
        assertEquals(0, directLaunches)
    }
}
