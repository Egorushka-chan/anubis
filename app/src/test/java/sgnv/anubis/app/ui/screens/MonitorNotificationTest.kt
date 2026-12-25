package sgnv.anubis.app.ui.screens

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class MonitorNotificationTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(NotificationManager::class.java)

    @Test fun opensExistingMonitorChannelForCurrentPackage() {
        val intent = monitorSettingsIntent(app)
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(app.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertEquals("anubis_monitor", intent.getStringExtra(Settings.EXTRA_CHANNEL_ID))
    }

    @Test fun distinguishesAppBlockFromChannelBlock() {
        manager.createNotificationChannel(NotificationChannel("anubis_monitor", "VPN", NotificationManager.IMPORTANCE_NONE))
        assertEquals("Уведомление мониторинга отключено", monitorNotificationStatus(manager))
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals("Все уведомления Anubis отключены", monitorNotificationStatus(manager))
    }

    @Test fun readsCurrentChannelWithoutCreatingIt() {
        assertEquals("Канал мониторинга недоступен", monitorNotificationStatus(manager))
        manager.createNotificationChannel(NotificationChannel("anubis_monitor", "VPN", NotificationManager.IMPORTANCE_LOW))
        assertEquals("Уведомление мониторинга разрешено", monitorNotificationStatus(manager))
    }
}
