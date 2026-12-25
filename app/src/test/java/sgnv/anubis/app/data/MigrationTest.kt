package sgnv.anubis.app.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sgnv.anubis.app.data.db.AppDatabase
import sgnv.anubis.app.data.model.ManagedApp
import sgnv.anubis.app.data.model.AppGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class MigrationTest {
    @Test fun upgradeFromThreePreservesAssignments() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration-test.db"
        val groups = listOf("LOCAL", "LOCAL_AUTO_UNFREEZE", "VPN_ONLY", "VPN_AUTO_UNFREEZE", "LAUNCH_VPN")
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE managed_apps (packageName TEXT NOT NULL PRIMARY KEY, [group] TEXT NOT NULL)")
            groups.forEachIndexed { i, group ->
                db.execSQL("INSERT INTO managed_apps VALUES (?, ?)", arrayOf("pkg.$i", group))
            }
            db.version = 3
        }
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        try {
            val rows = runBlocking { db.managedAppDao().getAll() }
            assertEquals(groups.mapIndexed { i, group -> ManagedApp("pkg.$i", AppGroup.valueOf(group)) },
                rows.sortedBy { it.packageName })
            assertEquals(4, db.openHelper.writableDatabase.version)
        } finally {
            db.close()
        }
    }
}
