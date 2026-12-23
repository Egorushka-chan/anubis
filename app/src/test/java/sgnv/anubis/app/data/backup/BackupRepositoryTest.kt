package sgnv.anubis.app.data.backup

import android.app.Application
import android.content.SharedPreferences
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sgnv.anubis.app.data.db.AppDatabase
import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.data.model.ManagedApp
import sgnv.anubis.app.data.repository.AppRepository
import sgnv.anubis.app.settings.AppSettings
import sgnv.anubis.app.shizuku.ShizukuManager
import sgnv.anubis.app.ui.MainViewModel
import sgnv.anubis.app.vpn.VpnClientType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BackupRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: BackupRepository
    private lateinit var prefs: SharedPreferences
    private val dao get() = db.managedAppDao()
    private val old = ManagedApp("old.app", AppGroup.VPN_ONLY)
    private val boot = AppSettings.KEY_FREEZE_ON_BOOT
    private val client = VpnClientType.KARING.packageName
    private val blocked = listOf("sgnv.anubis.app", "sgnv.anubis.app.nightly", "ru.yandex.androidkeyboard",
        "com.huawei.ims", "ru.yandex.key")

    @Before fun setup() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        prefs = AppSettings.prefs(context)
        repo = BackupRepository(prefs, db)
        prefs.edit().clear().putBoolean(boot, false).commit()
        runBlocking { dao.insert(old) }
    }

    @After fun close() = db.close()

    private fun config(vararg packages: String): String {
        val list = packages.joinToString(",") { "\"$it\"" }
        return """{"version":1,"settings":{"$boot":true},"groups":{"LOCAL":[$list]}}"""
    }

    @Test fun failedSecondInsertRollsBackDeleteAndFirstInsert() = runBlocking {
        db.openHelper.writableDatabase.execSQL(
            """CREATE TRIGGER fail_second BEFORE INSERT ON managed_apps
               WHEN NEW.packageName = 'fail.app' BEGIN SELECT RAISE(ABORT, 'test failure'); END"""
        )
        for (mode in ImportMode.entries) {
            val result = repo.import(config("new.app", "fail.app"), mode)
            assertTrue(result.toString(), result.exceptionOrNull()?.message.orEmpty().contains("test failure"))
            assertEquals(listOf(old), dao.getAll())
            assertEquals(mapOf(boot to false), prefs.all)
        }
    }

    @Test fun failedPreferencesCommitRestoresMissingKeysAndRollsBackRoom() = runBlocking {
        val failing = object : SharedPreferences by prefs {
            var fail = true
            override fun edit(): SharedPreferences.Editor {
                val editor = prefs.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        val result = editor.commit()
                        if (!fail) return result
                        fail = false
                        return false
                    }
                }
            }
        }
        val json = config("new.app").replace("true", """true,"launcher_safe_mode":true""")
        val result = BackupRepository(failing, db).import(json, ImportMode.REPLACE)
        assertEquals("Не удалось сохранить настройки", result.exceptionOrNull()?.message)
        assertEquals(listOf(old), dao.getAll())
        assertEquals(mapOf(boot to false), prefs.all)
    }

    @Test fun blockedOnlyOrDamagedReplacementDoesNotClearAnything() = runBlocking {
        for (json in listOf(config(client), config(blocked.first()), config("valid.app", " bad "))) {
            val result = repo.import(json, ImportMode.REPLACE)
            assertTrue(result.isFailure)
            assertEquals(listOf(old), dao.getAll())
            assertEquals(mapOf(boot to false), prefs.all)
        }
        assertTrue(repo.import("""{"version":1,"groups":{}}""", ImportMode.REPLACE).isSuccess)
        assertTrue(dao.getAll().isEmpty())
    }

    @Test fun mergeAndReplaceReportAllProtectedPackagesAndOnlyCountActualWrites() = runBlocking {
        val protected = blocked + client
        val json = config("new.app", old.packageName, *protected.toTypedArray())
        for (mode in listOf(ImportMode.MERGE, ImportMode.REPLACE)) {
            val result = repo.import(json, mode).getOrThrow()
            assertEquals(if (mode == ImportMode.MERGE) 1 else 2, result.totalAppsAdded)
            assertEquals(1, result.settingsApplied)
            assertEquals(mapOf(boot to true), prefs.all)
            assertEquals(if (mode == ImportMode.MERGE) old.group else AppGroup.LOCAL, dao.get(old.packageName)?.group)
            assertEquals(AppGroup.LOCAL, dao.get("new.app")?.group)
            assertEquals(protected.size, result.warnings.size)
            for (pkg in protected) {
                assertTrue(result.warnings.any { it.contains("$pkg (LOCAL)") })
                assertNull(dao.get(pkg))
            }
        }
    }

    @Test fun recoverOnlyUndoesSettingsIfRoomDidNotCommit() = runBlocking {
        val settings = BackupSettings(freezeOnBoot = true, launcherSafeMode = true)
        for (committed in listOf(false, true)) {
            ImportSettings(prefs).apply(settings, old.packageName, old.group)
            if (committed) dao.deleteAll()
            ImportSettings.recover(prefs, dao)
            assertEquals(committed, prefs.getBoolean(boot, false))
            assertEquals(committed, prefs.contains(AppSettings.KEY_LAUNCHER_SAFE_MODE))
            assertFalse(prefs.contains(ImportSettings.PENDING))
        }
    }

    @Test fun batchSelectionSeparatesMandatoryExclusionsFromConfirmableClients() {
        val mixed = MainViewModel.Assignment(blocked + client + "user.app", AppGroup.LOCAL, true)
        assertEquals(blocked, mixed.blocked)
        assertEquals(listOf(client), mixed.clients)
        assertTrue(mixed.hasSafeApps)
        val critical = mixed.copy(packages = blocked)
        assertFalse(critical.hasSafeApps)
        assertTrue(critical.clients.isEmpty())
    }

    @Test fun legacyCriticalAssignmentCannotReachFreezeAndCanBeRemoved() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val shizuku = ShizukuManager(context.packageManager)
        val apps = AppRepository(dao, context)
        for (pkg in blocked) {
            dao.insert(ManagedApp(pkg, AppGroup.LOCAL))
            assertFalse(apps.cycleGroup(pkg, vpnConfirmed = true))
            assertEquals(AppGroup.LOCAL, apps.getAppGroup(pkg))
            assertTrue(shizuku.freezeApp(pkg).exceptionOrNull() is IllegalArgumentException)
            apps.removeApp(pkg)
            assertNull(apps.getAppGroup(pkg))
        }
    }

    @Test fun directAndCycleAssignmentsNeedTheSamePermission() = runBlocking {
        val apps = AppRepository(dao, RuntimeEnvironment.getApplication())
        for (pkg in blocked) {
            assertFalse(apps.cycleGroup(pkg, vpnConfirmed = true))
            for (group in AppGroup.entries) assertFalse(apps.setAppGroup(pkg, group, vpnConfirmed = true))
            assertNull(dao.get(pkg))
        }
        assertFalse(apps.cycleGroup(client))
        assertFalse(apps.setAppGroup(client, AppGroup.LOCAL))
        assertTrue(apps.cycleGroup(client, vpnConfirmed = true))
        assertTrue(apps.setAppGroup(client, AppGroup.VPN_ONLY, vpnConfirmed = true))
        assertEquals(AppGroup.VPN_ONLY, dao.get(client)?.group)
        for (group in AppGroup.entries) {
            assertTrue(apps.cycleGroup("user.app"))
            assertEquals(group, dao.get("user.app")?.group)
        }
        assertTrue(apps.cycleGroup("user.app"))
        assertNull(dao.get("user.app"))
    }
}
