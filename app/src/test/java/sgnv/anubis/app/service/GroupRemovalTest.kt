package sgnv.anubis.app.service

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import sgnv.anubis.app.data.db.AppDatabase
import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.data.model.nextGroup
import sgnv.anubis.app.data.repository.AppRepository
import sgnv.anubis.app.shizuku.ShizukuManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GroupRemovalTest {
    private lateinit var db: AppDatabase
    private lateinit var apps: AppRepository
    private lateinit var removal: GroupRemoval
    private val pkg = "user.app"
    private var enabled: Boolean? = false
    private var vpn: Boolean? = false
    private var calls = 0
    private var allowed = true
    private var afterCall: Boolean? = true

    @Before fun setup() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        apps = AppRepository(db.managedAppDao(), context)
        removal = GroupRemoval(apps, { enabled }, { vpn }) {
            assertEquals(pkg, it)
            assertNotNull(apps.getAppGroup(pkg))
            calls++
            if (allowed) enabled = afterCall
            allowed
        }
    }

    @After fun close() = db.close()

    @Test fun menuWaitsForChoiceInEveryGroupAndNetworkState() = runBlocking {
        for (group in AppGroup.entries) for (active in listOf(true, false, null)) {
            vpn = active
            apps.setAppGroup(pkg, group)
            val prompt = removal.request(pkg)
            assertEquals(RemovalPrompt(pkg, group, active), prompt)
            // Closing the dialog performs no further operation.
            assertEquals(group, apps.getAppGroup(pkg))
            assertNull(removal.confirm(prompt!!, RemovalChoice.KEEP_DISABLED))
            assertNull(apps.getAppGroup(pkg))
            assertEquals(false, enabled)
        }
        assertEquals(0, calls)
    }

    @Test fun lastCycleStepRequiresConsentAndChecksAndroidBeforeDeleting() = runBlocking {
        for (group in AppGroup.entries) {
            val next = apps.getAppGroup(pkg).nextGroup()
            assertEquals(group, next)
            assertTrue(apps.setAppGroup(pkg, next!!))
        }
        val last = apps.getAppGroup(pkg)
        assertNull(last.nextGroup())
        val prompt = removal.request(pkg, last)!!
        assertEquals(AppGroup.LAUNCH_VPN, apps.getAppGroup(pkg))
        assertEquals(0, calls)
        assertNull(removal.confirm(prompt, RemovalChoice.UNFREEZE))
        assertEquals(true, enabled)
        assertNull(apps.getAppGroup(pkg))
        assertEquals(1, calls)
    }

    @Test fun shizukuDenialAndIneffectiveSuccessPreserveRecoveryUntilRetry() = runBlocking {
        for (group in AppGroup.entries) {
            enabled = false
            apps.setAppGroup(pkg, group)
            val prompt = removal.request(pkg)!!
            allowed = false
            val retry = removal.confirm(prompt, RemovalChoice.UNFREEZE)!!
            assertTrue(retry.failed)
            assertEquals(group, apps.getAppGroup(pkg))
            allowed = true
            afterCall = false
            assertTrue(removal.confirm(retry, RemovalChoice.UNFREEZE)!!.failed)
            assertEquals(group, apps.getAppGroup(pkg))
            afterCall = true
            assertNull(removal.confirm(retry, RemovalChoice.UNFREEZE))
            assertNull(apps.getAppGroup(pkg))
        }
    }

    @Test fun networkChangeRequiresNewConsentEvenWhenStateBecomesUnknown() = runBlocking {
        apps.setAppGroup(pkg, AppGroup.LOCAL)
        var prompt = removal.request(pkg)!!
        for (active in listOf(true, null, false)) {
            vpn = active
            prompt = removal.confirm(prompt, RemovalChoice.UNFREEZE)!!
            assertEquals(active, prompt.vpnActive)
            assertEquals(AppGroup.LOCAL, apps.getAppGroup(pkg))
        }
        assertEquals(0, calls)
    }

    @Test fun missingPackageIsNotProofOfSuccessfulUnfreeze() = runBlocking {
        apps.setAppGroup(pkg, AppGroup.LOCAL)
        val prompt = removal.request(pkg)!!
        afterCall = null
        val retry = removal.confirm(prompt, RemovalChoice.UNFREEZE)!!
        assertTrue(retry.failed)
        assertTrue(removal.confirm(retry, RemovalChoice.UNFREEZE)!!.failed)
        assertEquals(1, calls)
        assertEquals(AppGroup.LOCAL, apps.getAppGroup(pkg))
    }

    @Test fun staleCycleAndOldConfirmationDoNotRemoveNewGroup() = runBlocking {
        apps.setAppGroup(pkg, AppGroup.LAUNCH_VPN)
        val prompt = removal.request(pkg)!!
        apps.setAppGroup(pkg, AppGroup.VPN_ONLY)
        assertNull(removal.request(pkg, AppGroup.LAUNCH_VPN))
        for (choice in RemovalChoice.entries) assertNull(removal.confirm(prompt, choice))
        assertEquals(AppGroup.VPN_ONLY, apps.getAppGroup(pkg))
        assertEquals(0, calls)
    }

    @Test fun enabledOrUninstalledPackagesNeedNoShizuku() = runBlocking {
        for (state in listOf(true, null)) {
            enabled = state
            apps.setAppGroup(pkg, AppGroup.LOCAL)
            assertNull(removal.request(pkg))
            assertNull(apps.getAppGroup(pkg))
        }
        assertEquals(0, calls)
    }

    @Test fun packageManagerDistinguishesDisabledEnabledAndMissing() = runBlocking {
        val pm = RuntimeEnvironment.getApplication().packageManager
        val manager = ShizukuManager(pm)
        assertNull(manager.appEnabled(pkg))
        shadowOf(pm).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg }
        })
        pm.setApplicationEnabledSetting(pkg, PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0)
        assertTrue(manager.isAppFrozen(pkg))
        assertTrue(manager.isAppInstalled(pkg))
        val flow = GroupRemoval(apps, manager::appEnabled, { true }) {
            error("Already enabled outside Anubis")
        }
        apps.setAppGroup(pkg, AppGroup.LOCAL)
        val prompt = flow.request(pkg)!!
        pm.setApplicationEnabledSetting(pkg, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, 0)
        assertFalse(manager.isAppFrozen(pkg))
        assertNull(flow.confirm(prompt, RemovalChoice.UNFREEZE))
        assertNull(apps.getAppGroup(pkg))
    }
}
