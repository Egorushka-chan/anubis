package sgnv.anubis.app.data.repository

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.data.model.ManagedApp

class AutoSelectTest {
    @Test fun onlyNewAssignmentsCountAndProtectedPackagesStayOut() = runBlocking {
        val original = AppGroup.entries.associateBy { "ru.yandex.app${it.ordinal}" }
        val stored = original.toMutableMap()
        val installed = original.keys + setOf("ru.sberbankmobile", "ru.yandex.androidkeyboard", "other.app")
        val insertNew: suspend (List<ManagedApp>) -> List<Long> = { apps ->
            apps.map { app ->
                if (stored.putIfAbsent(app.packageName, app.group) == null) stored.size.toLong() else -1L
            }
        }
        assertEquals(1, addRestrictedApps(installed, insertNew))
        assertEquals(0, addRestrictedApps(installed, insertNew))
        assertEquals(original + ("ru.sberbankmobile" to AppGroup.LOCAL), stored)
    }
}
