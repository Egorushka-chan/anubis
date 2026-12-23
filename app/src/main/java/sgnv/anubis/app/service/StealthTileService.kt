package sgnv.anubis.app.service

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.os.Build
import sgnv.anubis.app.AnubisApp
import sgnv.anubis.app.R
import sgnv.anubis.app.shizuku.ShizukuStatus

class StealthTileService : TileService() {
    private val app get() = application as AnubisApp

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    // Only API 34+ provides the PendingIntent overload.
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun toggle() {
        // A manual client or a confirmation may need a window. Starting from a
        // background service after freezing packages is blocked on recent Android.
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(ProtectionActionActivity.pending(this, StealthWidgetProvider.ACTION_TOGGLE))
        } else {
            startActivityAndCollapse(ProtectionActionActivity.toggleIntent(this))
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val active = app.vpnClientManager.refreshVpnState()?.active
        tile.state = when (active) {
            null -> Tile.STATE_UNAVAILABLE
            true -> Tile.STATE_ACTIVE
            false -> Tile.STATE_INACTIVE
        }
        tile.label = when {
            app.shizukuManager.status.value != ShizukuStatus.READY -> "Shizuku недоступен"
            app.orchestrator.paused.value -> "Защита на паузе"
            app.orchestrator.problems.value.isNotEmpty() -> "Ошибка заморозки"
            active == null -> "Проверяю VPN"
            active -> getString(R.string.stealth_status_on)
            else -> getString(R.string.stealth_status_off)
        }
        tile.updateTile()
    }

    companion object {
        fun refresh(context: Context) {
            runCatching { requestListeningState(context, ComponentName(context, StealthTileService::class.java)) }
        }
    }
}
