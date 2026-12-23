package sgnv.anubis.app.service

import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import sgnv.anubis.app.AnubisApp
import sgnv.anubis.app.R
import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.settings.AppSettings
import sgnv.anubis.app.shizuku.shizukuUnavailableMessageRes

/**
 * Transparent activity launched from home-screen pinned shortcuts AND from the
 * `anubis://<packageName>` URL scheme (issue #9 — integration with launcher
 * widgets like AppFolderWidget, Tasker, etc.).
 *
 * Two entry paths:
 *  - Pinned shortcut: use only the package name. A legacy group extra can be
 *    stale. After removal from all groups, launch like a normal launcher icon.
 *  - URL: external `anubis://ru.ozon.app.android` — packageName comes from the
 *    URI host, group is always looked up via the repository. Unmanaged packages
 *    are rejected (finish without action) so arbitrary apps cannot unfreeze each
 *    other through this activity.
 */
class ShortcutActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) { finish(); return }
        val data = intent.data
        val isUrlLaunch = data?.scheme == URL_SCHEME
        val packageName = if (isUrlLaunch) data.host else intent.getStringExtra(EXTRA_PACKAGE)
        if (packageName.isNullOrBlank()) { finish(); return }

        val app = applicationContext as AnubisApp
        val shizukuManager = app.shizukuManager

        lifecycleScope.launch {
            val message = launchShortcut(
                isUrlLaunch = isUrlLaunch,
                enabled = {
                    try {
                        packageManager.getApplicationInfo(packageName, PackageManager.MATCH_DISABLED_COMPONENTS).enabled
                    } catch (e: PackageManager.NameNotFoundException) {
                        null
                    }
                },
                currentGroup = { app.appRepository.getAppGroup(packageName) },
                awaitShizuku = {
                    val error = shizukuUnavailableMessageRes(shizukuManager.awaitInitialStatus())
                    if (error == null) shizukuManager.awaitUserService()
                    error
                },
                launchDirect = { app.vpnClientManager.launchApp(packageName) },
                launchManaged = { group -> launchManaged(app, packageName, group) },
            )
            if (message != null) {
                Toast.makeText(this@ShortcutActivity, getString(message, packageName), Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }

    private suspend fun launchManaged(app: AnubisApp, packageName: String, group: AppGroup) {
        val manager = app.vpnClientManager
        val client = AppSettings.loadSelectedVpnClient(this)
        when (group) {
            AppGroup.LOCAL, AppGroup.LOCAL_AUTO_UNFREEZE -> {
                manager.refreshVpnState()
                manager.detectActiveVpnClient()
                val detectedPkg = manager.activeVpnPackage.value
                val owner = manager.activeVpnClient.value?.packageName ?: detectedPkg
                val stopClient = owner?.let { AppSettings.loadSelectedVpnClient(this, it) } ?: client
                app.orchestrator.launchLocal(packageName, stopClient, detectedPkg)
            }
            AppGroup.VPN_ONLY, AppGroup.VPN_AUTO_UNFREEZE, AppGroup.LAUNCH_VPN -> {
                app.orchestrator.launchWithVpn(packageName, client, freezeConfirmation())
            }
        }
        app.orchestrator.lastError.value?.let {
            Toast.makeText(this, it, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        const val URL_SCHEME = "anubis"
        const val EXTRA_PACKAGE = "package"
    }
}

/** Returns the toast for a direct launch or a rejection. Managed launches report their own errors. */
internal suspend fun launchShortcut(
    isUrlLaunch: Boolean,
    enabled: () -> Boolean?,
    currentGroup: suspend () -> AppGroup?,
    awaitShizuku: suspend () -> Int?,
    launchDirect: suspend () -> Boolean,
    launchManaged: suspend (AppGroup) -> Unit,
): Int? {
    var isEnabled = enabled() ?: return R.string.shortcut_app_not_installed
    if (currentGroup() != null) {
        val error = awaitShizuku()
        // The user may have changed or removed the assignment during the wait.
        val group = currentGroup()
        isEnabled = enabled() ?: return R.string.shortcut_app_not_installed
        if (group != null) {
            if (error != null) return error
            launchManaged(group)
            return null
        }
    }
    if (isUrlLaunch) return R.string.shortcut_app_not_managed
    if (!isEnabled) return R.string.shortcut_app_disabled
    return if (launchDirect()) R.string.shortcut_rules_inactive else R.string.shortcut_launch_failed
}
