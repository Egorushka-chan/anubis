package sgnv.anubis.app.vpn

import android.app.BroadcastOptions
import android.os.Build
import android.content.Context
import sgnv.anubis.app.service.StealthVpnService
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import sgnv.anubis.app.shizuku.ShizukuManager
import sgnv.anubis.app.util.AppLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** null snapshot means unknown. A known snapshot without a handle means VPN is off. */
data class VpnSnapshot(val handle: Long?) {
    val active get() = handle != null
}

class VpnClientManager(
    private val context: Context,
    private val shizukuManager: ShizukuManager
) {

    private val _vpnActive = MutableStateFlow(false)
    val vpnActive: StateFlow<Boolean> = _vpnActive

    private val _activeVpnClient = MutableStateFlow<VpnClientType?>(null)
    val activeVpnClient: StateFlow<VpnClientType?> = _activeVpnClient

    /** Raw package name of active VPN app (even if not in our known list) */
    private val _activeVpnPackage = MutableStateFlow<String?>(null)
    val activeVpnPackage: StateFlow<String?> = _activeVpnPackage

    private val _snapshot = MutableStateFlow<VpnSnapshot?>(null)
    val snapshot: StateFlow<VpnSnapshot?> = _snapshot

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun getInstalledClients(): List<VpnClientType> {
        return VpnClientType.entries.filter { isInstalled(it) }
    }

    fun isInstalled(type: VpnClientType): Boolean {
        return try {
            context.packageManager.getApplicationInfo(type.packageName, 0)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun sendKaring(action: String): Boolean {
        val pkg = VpnClientType.KARING.packageName
        val intent = Intent("$pkg.action.$action").setPackage(pkg)
        return try {
            if (context.packageManager.queryBroadcastReceivers(intent, 0).none {
                    it.activityInfo.exported && it.activityInfo.enabled
                }) return false
            // Android 14+: let Karing validate our package against its own allowlist.
            if (Build.VERSION.SDK_INT >= 34) {
                val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
                context.sendBroadcast(intent, null, options.toBundle())
            } else {
                context.sendBroadcast(intent)
            }
            true
        } catch (e: Exception) {
            AppLogger.e(TAG, "Karing $action failed", e)
            false
        }
    }

    /**
     * Start VPN via Shizuku shell command.
     * For TOGGLE: sends toggle only if VPN is currently off.
     * For MANUAL: just opens the app.
     */
    suspend fun startVPN(client: SelectedVpnClient): String? {
        if (client.knownType == VpnClientType.KARING) {
            return if (sendKaring("CONNECT")) null else "Автоматизация Karing недоступна"
        }
        val knownType = client.knownType
        if (knownType != null) {
            val control = VpnClientControls.getControlForClient(client)
            when (control.mode) {
                VpnControlMode.SEPARATE -> {
                    val cmd = control.buildStartCommand(client)
                    if (cmd == null) {
                        val controlError = control.buildStartCommandFailureMessage(client)
                        if (controlError != null) {
                            Log.w(TAG, controlError)
                            return controlError
                        }
                        launchApp(client.packageName)
                        return null
                    }
                    // Shell commands need UserService — binder freeze before us didn't.
                    shizukuManager.awaitUserService(500)
                    val result = shizukuManager.execShellCommand(*cmd)
                    if (result.isFailure) {
                        Log.w(TAG, "Start failed for ${client.displayName}", result.exceptionOrNull())
                        launchApp(client.packageName)
                    }
                }
                VpnControlMode.TOGGLE -> {
                    if (!_vpnActive.value) {
                        val cmd = control.buildStartCommand(client)
                        if (cmd == null) {
                            val controlError = control.buildStartCommandFailureMessage(client)
                            if (controlError != null) {
                                Log.w(TAG, controlError)
                                return controlError
                            }
                            launchApp(client.packageName)
                            return null
                        }
                        shizukuManager.awaitUserService(500)
                        val result = shizukuManager.execShellCommand(*cmd)
                        if (result.isFailure) {
                            Log.w(TAG, "Toggle-start failed for ${client.displayName}", result.exceptionOrNull())
                            launchApp(client.packageName)
                        }
                    }
                }
                VpnControlMode.MANUAL -> launchApp(client.packageName)
            }
        } else {
            // Custom / unknown client — just open it
            launchApp(client.packageName)
        }
        return null
    }

    suspend fun stopVPN(client: SelectedVpnClient) {
        if (client.knownType == VpnClientType.KARING) {
            sendKaring("DISCONNECT")
            return
        }
        val knownType = client.knownType
        if (knownType != null) {
            val control = VpnClientControls.getControlForClient(client)
            when (control.mode) {
                VpnControlMode.SEPARATE -> {
                    val cmd = control.buildStopCommand(client) ?: return
                    shizukuManager.awaitUserService(500)
                    val result = shizukuManager.execShellCommand(*cmd)
                    if (result.isFailure) Log.w(TAG, "Stop failed for ${client.displayName}", result.exceptionOrNull())
                }
                VpnControlMode.TOGGLE -> {
                    if (_vpnActive.value) {
                        val cmd = control.buildStartCommand(client) ?: return
                        shizukuManager.awaitUserService(500)
                        val result = shizukuManager.execShellCommand(*cmd)
                        if (result.isFailure) Log.w(TAG, "Toggle-stop failed for ${client.displayName}", result.exceptionOrNull())
                    }
                }
                VpnControlMode.MANUAL -> { /* caller handles via force-stop */ }
            }
        }
        // For custom clients: caller handles via force-stop
    }

    suspend fun launchApp(packageName: String, allowed: () -> Boolean = { true }): Boolean {
        // After unfreezeApp the binder call returns immediately, but PackageManager's
        // launcher-intent cache lags briefly — getLaunchIntentForPackage returns null
        // for ~100–300 ms while PM rebuilds. Without polling, the first tap on a
        // shortcut/URL silently no-ops; the second tap works because the app is
        // already in the cache. Already-launchable apps return on the first
        // iteration (no delay), so this costs nothing on the happy path.
        val launchIntent = withTimeoutOrNull(LAUNCH_INTENT_POLL_TIMEOUT_MS) {
            var intent = context.packageManager.getLaunchIntentForPackage(packageName)
            while (intent == null) {
                delay(50)
                intent = context.packageManager.getLaunchIntentForPackage(packageName)
            }
            intent
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (launchIntent == null || !allowed()) return false
        return try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            true
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to launch $packageName", e)
            false
        }
    }

    @Synchronized
    fun startMonitoringVpn() {
        if (networkCallback != null) return
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                AppLogger.i(TAG, "VPN network available: id=${network.hashCode()}")
                refreshVpnState()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                refreshVpnState()
            }

            override fun onLinkPropertiesChanged(network: Network, links: android.net.LinkProperties) {
                refreshVpnState()
            }

            override fun onLost(network: Network) {
                AppLogger.i(TAG, "VPN network lost: id=${network.hashCode()}")
                refreshVpnState(network)
            }
        }
        try {
            connectivity.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (e: Exception) {
            // Leave it unset so the service can retry without restarting the process.
            AppLogger.e(TAG, "registerNetworkCallback failed", e)
        }
        refreshVpnState()
    }

    @Synchronized
    fun refreshVpnState(exclude: Network? = null): VpnSnapshot? {
        val next = readVpn(exclude)
        if (next != _snapshot.value) {
            _activeVpnClient.value = null
            _activeVpnPackage.value = null
            _snapshot.value = next
        }
        if (next != null) _vpnActive.value = next.active
        return next
    }

    // Do not infer "off" on a failed query. During takeover there may be BOTH
    // VPNs in the list. Exclude only our temporary interface, never the real VPN.
    private fun readVpn(exclude: Network?): VpnSnapshot? {
        return try {
            for (network in connectivity.allNetworks) {
                if (network == exclude) continue
                val caps = connectivity.getNetworkCapabilities(network) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (Build.VERSION.SDK_INT >= 30 && caps.ownerUid == android.os.Process.myUid()) continue
                val links = connectivity.getLinkProperties(network) ?: return null
                if (StealthVpnService.dummyVpnInFlight && links.linkAddresses.any {
                        it.prefixLength == 32 && it.address.hostAddress == StealthVpnService.DUMMY_VPN_ADDRESS
                    }) continue
                return VpnSnapshot(network.networkHandle)
            }
            VpnSnapshot(null)
        } catch (e: Exception) {
            AppLogger.e(TAG, "VPN state unavailable", e)
            null
        }
    }

    /**
     * Detect which VPN client is currently providing the active VPN connection.
     * Tries multiple strategies — first success wins.
     */
    suspend fun detectActiveVpnClient(): VpnClientType? {
        if (!_vpnActive.value) {
            _activeVpnClient.value = null
            _activeVpnPackage.value = null
            return null
        }

        val network = snapshot.value ?: return null
        val handle = network.handle ?: return null
        val pkg = getVpnOwnerPackage(handle)
        if (snapshot.value != network) return null
        _activeVpnPackage.value = pkg
        val client = if (pkg != null) VpnClientType.fromPackageName(pkg) else null
        _activeVpnClient.value = client
        return client
    }

    /**
     * Multi-strategy VPN owner detection:
     * 1. Shell: dumpsys connectivity — grep "Transports: VPN" and extract OwnerUid
     * 2. Shell: check which known client has a foreground service
     */
    private suspend fun getVpnOwnerPackage(handle: Long): String? {
        if (Build.VERSION.SDK_INT >= 30) {
            val uid = runCatching {
                connectivity.getNetworkCapabilities(Network.fromNetworkHandle(handle))?.ownerUid
            }.getOrNull()
            if (uid != null && uid > 0 && uid != android.os.Process.myUid()) {
                context.packageManager.getPackagesForUid(uid)?.singleOrNull()?.let { return it }
            }
        }
        // Strategy 1: dumpsys connectivity — authoritative, works for ANY app
        val dumpsysResult = getVpnOwnerByDumpsys(handle)
        if (dumpsysResult != null) return dumpsysResult

        // Strategy 2: check foreground services of known clients
        val fgResult = getVpnOwnerByForegroundService()
        if (fgResult != null) return fgResult

        return null
    }

    private suspend fun getVpnOwnerByDumpsys(handle: Long): String? {
        // Exclude our own dummy VPN (StealthVpnService) from OwnerUid candidates —
        // otherwise after disable() dumpsys can still list our dummy first and we'd
        // report ourselves as the active external VPN client.
        val myUid = android.os.Process.myUid()

        // Modern Android can list WIFI|VPN or CELLULAR|VPN. Match the handle
        // of this exact network rather than the next UID after a VPN request.
        val uidStr = shizukuManager.runCommandWithOutput(
            "sh", "-c",
            "dumpsys connectivity 2>/dev/null | grep -F 'handle{$handle}' | " +
                "grep -oE 'OwnerUid: [0-9]+' | head -1 | grep -oE '[0-9]+'"
        )
        var uid = uidStr?.trim()?.toIntOrNull()
        if (uid == null && Build.VERSION.SDK_INT <= 30) {
            // Older NetworkAgentInfo omits the handle.
            uid = shizukuManager.runCommandWithOutput(
                "sh", "-c",
                "dumpsys connectivity 2>/dev/null | grep -E 'type: VPN|Transports: [A-Z_|]*VPN' | " +
                    "grep -oE 'OwnerUid: [0-9]+' | head -1 | grep -oE '[0-9]+'"
            )?.trim()?.toIntOrNull()
        }

        if (uid != null && uid > 0 && uid != myUid) {
            val pkgOutput = shizukuManager.runCommandWithOutput(
                "sh", "-c",
                "pm list packages --uid $uid 2>/dev/null | head -1"
            )?.trim()
            val pkg = pkgOutput?.removePrefix("package:")?.split("\\s+".toRegex())?.firstOrNull()?.trim()
            // Second line of defense: if the resolved package is ours anyway
            // (shared UID, unexpected dumpsys formatting), drop it.
            if (!pkg.isNullOrBlank() && pkg != context.packageName) return pkg
        }

        return null
    }

    private suspend fun getVpnOwnerByForegroundService(): String? {
        for (client in VpnClientType.entries) {
            val output = shizukuManager.runCommandWithOutput(
                "sh", "-c",
                "dumpsys activity services ${client.packageName} 2>/dev/null | grep -c 'isForeground=true'"
            )
            if ((output?.trim()?.toIntOrNull() ?: 0) > 0) {
                return client.packageName
            }
        }
        return null
    }

    companion object {
        private const val TAG = "VpnClientManager"

        /**
         * Ceiling for the getLaunchIntentForPackage poll after unfreezeApp. Typical
         * PM settle time is 100–300 ms; 1500 ms covers slow OEMs and also bounds the
         * wait for genuinely-uninstalled packages (rare — caller usually knows the
         * package is managed and installed).
         */
        private const val LAUNCH_INTENT_POLL_TIMEOUT_MS = 1_500L
    }
}
