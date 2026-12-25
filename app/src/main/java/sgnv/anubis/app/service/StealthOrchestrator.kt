package sgnv.anubis.app.service

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import androidx.core.content.edit
import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.data.repository.AppRepository
import sgnv.anubis.app.settings.AppSettings
import sgnv.anubis.app.shizuku.ShizukuManager
import sgnv.anubis.app.util.AppLogger
import sgnv.anubis.app.vpn.SelectedVpnClient
import sgnv.anubis.app.vpn.VpnClientControls
import sgnv.anubis.app.vpn.VpnClientManager
import sgnv.anubis.app.vpn.VpnControlMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import sgnv.anubis.app.shizuku.ShizukuStatus
import sgnv.anubis.app.vpn.VpnClientType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import sgnv.anubis.app.AnubisApp

/**
 * Core logic:
 *
 * LOCAL ("No VPN") and VPN_ONLY are always frozen by default.
 * They are only unfrozen when the user explicitly launches them from the home screen.
 *
 * enable (VPN ON):  freeze LOCAL group
 * disable (VPN OFF): freeze VPN_ONLY group
 *
 * launchWithVpn: ensure VPN is on + restricted frozen → unfreeze this app → launch
 * launchLocal:     ensure VPN is off + vpn_only frozen → unfreeze this app → launch
 */
class StealthOrchestrator(
    private val context: Context,
    private val shizukuManager: ShizukuManager,
    private val vpnClientManager: VpnClientManager,
    private val repository: AppRepository,
) {
    private val _state = MutableStateFlow(StealthState.DISABLED)
    val state: StateFlow<StealthState> = _state

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    fun clearError() { _lastError.value = null }

    /**
     * Tracks the in-flight enable/disable job so the UI can interrupt a long wait
     * (e.g. user picked a wrong client and is stuck on the 90 s MANUAL_VPN_WAIT_MS).
     * Volatile because [cancelOngoing] is called from the UI thread while [enable]
     * /[disable] mutate this field on Dispatchers.Default.
     */
    @Volatile
    private var currentJob: Job? = null

    /**
     * Whether a transitional operation can be cancelled by the user. Exposed as a
     * StateFlow so the cancel button in HomeScreen can render only when there's
     * actually something to cancel (i.e. enable() with VPN-up wait is in flight).
     */
    private val _cancellable = MutableStateFlow(false)
    val cancellable: StateFlow<Boolean> = _cancellable

    /**
     * Request cancellation of the currently running enable/disable operation.
     * No-op if nothing is in flight. The orchestrator will roll back any
     * already-applied side effects (re-freeze idle client, unfreeze
     * LOCAL_AUTO_UNFREEZE) so we don't leave the user with a half-enabled state.
     */
    fun cancelOngoing() {
        currentJob?.cancel(CancellationException("user-cancelled"))
    }

    /**
     * Master pause (#145). When true, the orchestrator stops reacting to *external*
     * VPN-up/down events — automatic reconciliation returns without
     * touching any group. Explicit user actions (toggle Stealth from Home or tile,
     * shortcut launches, manual freeze/unfreeze) keep working — they're explicit
     * intent and the user is in control. Already-frozen apps stay frozen; user
     * unfreezes them via Recovery → "Разморозить всё" if they want to.
     *
     * Backed by SharedPreferences so the state survives process death — if the user
     * paused us before going to bed, we're still paused after a reboot.
     */
    private val _paused = MutableStateFlow(
        AppSettings.prefs(context).getBoolean(AppSettings.KEY_PAUSED, false)
    )
    val paused: StateFlow<Boolean> = _paused

    fun setPaused(value: Boolean) {
        if (_paused.value == value) return
        _paused.value = value
        AppSettings.prefs(context).edit { putBoolean(AppSettings.KEY_PAUSED, value) }
        AppLogger.i(TAG, "paused=$value")
        // Refresh out-of-process surfaces so the user sees the change wherever they
        // toggled from — Home, Settings, the QS tile, or the widget. Each of these
        // observes its own state silo, so changing one doesn't propagate without a push.
        PauseWidgetProvider.updateAllWidgets(context)
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, PauseTileService::class.java)
            )
        }
    }

    /**
     * Sync stealth state from reality.
     * Called on onResume — handles state changes made by ShortcutActivity or TileService.
     */
    fun syncState() {
        val vpnActive = vpnClientManager.vpnActive.value
        // If VPN is on, we're in stealth mode (spies should be frozen)
        // If VPN is off, stealth is disabled
        val newState = if (vpnActive) StealthState.ENABLED else StealthState.DISABLED
        val previous = _state.value
        if (previous != StealthState.ENABLING
            && previous != StealthState.DISABLING
            && previous != StealthState.UNFREEZING
        ) {
            _state.compareAndSet(previous, newState)
        }
    }

    /** Short status string for widget display; null when idle. */
    private val _progressText = MutableStateFlow<String?>(null)
    val progressText: StateFlow<String?> = _progressText

    /** Version counter — incremented on any freeze/unfreeze to trigger UI refresh */
    private val _frozenVersion = MutableStateFlow(0L)
    val frozenVersion: StateFlow<Long> = _frozenVersion

    /** Easter-egg benchmark: emits "Заморожено N за X.Xс" / "Разморожено ..." after group ops. */
    private val _benchmark = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val benchmark: SharedFlow<String> = _benchmark

    private val transition = Mutex()
    private val app get() = context.applicationContext as AnubisApp
    private val _problems = MutableStateFlow<List<String>>(emptyList())
    val problems: StateFlow<List<String>> = _problems
    @Volatile private var preparing = false

    /** Cancellation must never turn into a successful launch, even if a late callback says ON. */
    private suspend fun switch(
        target: StealthState,
        timeout: Long,
        operation: suspend () -> Boolean,
    ): Boolean = withContext(Dispatchers.Default) {
        if (!transition.tryLock()) return@withContext false
        _lastError.value = null
        _state.value = target
        val job = app.scope.async { operation() }
        currentJob = job
        _cancellable.value = true
        try {
            val result = withTimeoutOrNull(timeout) { job.await() }
            if (result == null) errorMessage("Время ожидания истекло. Проверьте состояние VPN.")
            result == true
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            errorMessage("Операция отменена.")
        } catch (e: Exception) {
            AppLogger.e(TAG, "VPN switch failed", e)
            errorMessage("Ошибка переключения VPN.")
        } finally {
            job.cancel()
            preparing = false
            currentJob = null
            _cancellable.value = false
            _progressText.value = null
            val active = vpnClientManager.refreshVpnState()?.active ?: vpnClientManager.vpnActive.value
            _state.value = if (active) StealthState.ENABLED else StealthState.DISABLED
            transition.unlock()
            // An interrupted binder call may complete later. Recheck after it releases the mutex.
            if (job.isCancelled) app.scope.launch { reconcile(explicit = true) }
        }
    }

    private fun errorMessage(message: String): Boolean {
        _lastError.value = message
        return false
    }

    private fun ready(): Boolean {
        shizukuManager.refreshStatus()
        return shizukuManager.status.value == ShizukuStatus.READY
    }

    private fun checkShizuku(): Boolean =
        ready() || errorMessage("Нет доступа к Shizuku. Проверьте запуск и разрешение.")

    suspend fun enable(client: SelectedVpnClient, confirm: FreezeConfirmation): Boolean {
        val manual = client.controlMode == VpnControlMode.MANUAL || client.knownType == VpnClientType.KARING
        return switch(StealthState.ENABLING, if (manual) MANUAL_TOTAL_OP_TIMEOUT_MS else TOTAL_OP_TIMEOUT_MS) {
            if (!checkShizuku()) return@switch false
            preparing = true
            val connected = connect(client, confirm)
            currentCoroutineContext().ensureActive()
            preparing = false
            // On failure restore only what the actual network permits.
            reconcile(explicit = true)
            connected && vpnClientManager.refreshVpnState()?.active == true && checkShizuku()
        }
    }

    private suspend fun connect(client: SelectedVpnClient, confirm: FreezeConfirmation): Boolean {
        if (vpnClientManager.refreshVpnState()?.active == true) return true
        if (shouldFreezeClientInIdle(client.packageName)) {
            val result = shizukuManager.unfreezeApp(client.packageName)
            logShizukuFailure("enable.unfreezeClient", client.packageName, result)
        }
        if (shizukuManager.isAppFrozen(client.packageName)) {
            return errorMessage("VPN-клиент ${client.displayName} заморожен.")
        }

        _progressText.value = "Замораживаю…"
        val batch = Batch()
        app.groupOpMutex.withLock {
            for (action in GroupPolicy.actions(active = true).filter { it.freeze }) {
                changeGroup(action, batch) { shizukuManager.status.value == ShizukuStatus.READY }
            }
        }
        bumpVersion()
        if (!checkShizuku()) return false
        val network = vpnClientManager.refreshVpnState() ?: return errorMessage("Не удалось проверить VPN.")
        if (!GroupPolicy.allowConnection(batch.failed, network.active, confirm)) {
            return errorMessage("Подключение отменено.")
        }
        currentCoroutineContext().ensureActive()
        if (!checkShizuku()) return false
        when (vpnClientManager.refreshVpnState()?.active) {
            true -> return true
            null -> return errorMessage("Не удалось проверить VPN.")
            false -> Unit
        }
        _progressText.value = "Запускаю VPN…"
        val startError = vpnClientManager.startVPN(client)
        val karing = client.knownType == VpnClientType.KARING
        if (startError != null && !karing) return errorMessage(startError)
        if (startError == null && client.controlMode != VpnControlMode.MANUAL) {
            if (waitForVpnOn(AUTO_VPN_WAIT_MS)) return true
            if (!karing) return errorMessage("VPN не подключился. Проверьте ${client.displayName}.")
        }
        if (karing) {
            // Broadcast delivery does not imply consent or an allowed sender.
            if (vpnClientManager.refreshVpnState()?.active == true) return true
            if (!vpnClientManager.launchApp(client.packageName)) return errorMessage("Не удалось открыть Karing.")
        }
        _progressText.value = "Подключите VPN в ${client.displayName}…"
        return waitForVpnOn(MANUAL_VPN_WAIT_MS) ||
            errorMessage(if (karing) "VPN не подключён. Проверьте разрешение автоматизации Karing для ${context.packageName}."
                else "VPN не подключён. Приложение не запущено.")
    }

    suspend fun disable(expected: Long?): Boolean =
        switch(StealthState.DISABLING, TOTAL_OP_TIMEOUT_MS) {
            val snapshot = vpnClientManager.refreshVpnState() ?: return@switch errorMessage("Не удалось проверить VPN.")
            val handle = expected ?: return@switch false
            if (handle != snapshot.handle) return@switch false
            val owner = vpnClientManager.ownerForStop(handle)
                ?: return@switch errorMessage("Не удалось подтвердить владельца VPN. Отключите VPN в приложении клиента.")
            val client = AppSettings.loadSelectedVpnClient(context, owner)
            _progressText.value = "Отключаю VPN…"
            val stopped = stopVpn(client, owner, handle)
            _state.value = StealthState.UNFREEZING
            reconcile(explicit = true)
            if (!stopped || vpnClientManager.refreshVpnState()?.active != false) {
                errorMessage("VPN не отключён. Проверьте подключение в VPN-клиенте.")
            } else true
        }

    suspend fun launchWithVpn(packageName: String, vpnClient: SelectedVpnClient, confirm: FreezeConfirmation) {
        _lastError.value = null
        if (vpnClientManager.refreshVpnState()?.active != true) {
            if (!enable(vpnClient, confirm)) return
            if (!app.awaitLaunchWindow()) {
                errorMessage("Запуск отменён. Проверьте VPN и Shizuku.")
                return
            }
        }
        launchChecked(packageName, needsVpn = true)
    }

    suspend fun launchLocal(packageName: String) {
        _lastError.value = null
        val network = vpnClientManager.refreshVpnState() ?: return
        if (network.active && !disable(network.handle)) return
        launchChecked(packageName, needsVpn = false)
    }

    private suspend fun launchChecked(pkg: String, needsVpn: Boolean) = withContext(Dispatchers.IO) {
        fun allowed() = GroupPolicy.canLaunch(needsVpn, vpnClientManager.refreshVpnState()?.active, ready())
        val launched = app.groupOpMutex.withLock {
            if (!allowed()) return@withLock false
            if (shizukuManager.isAppFrozen(pkg)) {
                val result = shizukuManager.unfreezeApp(pkg)
                logShizukuFailure("launch.unfreeze", pkg, result)
                bumpVersion()
                if (result.isFailure) return@withLock false
            }
            // The PM launch-intent poll can take 1.5 s. Check again after the poll.
            vpnClientManager.launchApp(pkg, ::allowed)
        }
        if (!launched) {
            errorMessage("Приложение не запущено. Проверьте VPN и Shizuku.")
            reconcile(explicit = true)
        }
    }

    /**
     * Manual freeze/unfreeze from context menu.
     */
    suspend fun toggleAppFrozen(packageName: String) {
        app.groupOpMutex.withLock {
            if (!checkShizuku()) return
            val frozen = shizukuManager.isAppFrozen(packageName)
            val result = if (frozen) shizukuManager.unfreezeApp(packageName)
                else shizukuManager.freezeApp(packageName)
            logShizukuFailure("toggleAppFrozen", packageName, result)
            if (result.isFailure || shizukuManager.isAppFrozen(packageName) == frozen) {
                errorMessage("Не удалось изменить состояние приложения. Проверьте Shizuku.")
            }
            bumpVersion()
        }
    }

    // --- Helpers ---

    private fun bumpVersion() {
        _frozenVersion.value++
    }

    private suspend fun stopVpn(client: SelectedVpnClient, detectedPackage: String, handle: Long): Boolean {
        if (vpnClientManager.refreshVpnState()?.handle != handle) return false
        if (client.knownType == VpnClientType.KARING) {
            // Karing can authenticate this sender. Do not force-stop another client's tunnel.
            vpnClientManager.stopVPN(client)
            return waitForVpnOff(VPN_OFF_WAIT_AFTER_API_STOP_MS)
        }
        AppLogger.i(TAG, "Stopping VPN requested: client=${client.packageName}, detected=${detectedPackage.orEmpty()}")
        // Step 1: API stop — only for SEPARATE mode (explicit stop command).
        // TOGGLE is unreliable for stop (can re-enable immediately), skip to dummy VPN.
        if (client.controlMode == VpnControlMode.SEPARATE) {
            vpnClientManager.stopVPN(client)
            if (waitForVpnOff(VPN_OFF_WAIT_AFTER_API_STOP_MS)) {
                AppLogger.i(TAG, "VPN stopped after API stop: ${client.packageName}")
                return true
            }
        }

        // Step 2: Dummy VPN — take over as VPN, system kills theirs
        if (vpnClientManager.refreshVpnState()?.handle != handle) return false
        StealthVpnService.disconnect(context)
        if (waitForVpnOff(VPN_OFF_WAIT_AFTER_DUMMY_MS)) {
            AppLogger.i(TAG, "VPN stopped after dummy takeover: ${client.packageName}")
            return true
        }

        // Step 3: Force-stop the detected VPN app
        if (vpnClientManager.refreshVpnState()?.handle != handle) return false
        val pkg = detectedPackage
        shizukuManager.forceStopApp(pkg)
            .also { logShizukuFailure("stopVpn.forceStopApp", pkg, it) }
        val stopped = waitForVpnOff(VPN_OFF_WAIT_AFTER_FORCE_STOP_MS)
        if (stopped) {
            AppLogger.i(TAG, "VPN stopped after force-stop: $pkg")
        } else {
            AppLogger.e(TAG, "VPN is still active after stop sequence: $pkg")
        }
        return stopped
    }

    private class Batch {
        val failed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val frozen = AtomicInteger()
        val unfrozen = AtomicInteger()
    }

    private suspend fun changeGroup(action: GroupAction, batch: Batch, current: () -> Boolean) {
        val packages = repository.getPackagesByGroup(action.group)
        suspend fun change(pkg: String) {
            if (!shizukuManager.isAppInstalled(pkg) || shizukuManager.isAppFrozen(pkg) == action.freeze) return
            if (!current()) return
            val result = if (action.freeze) shizukuManager.freezeApp(pkg) else shizukuManager.unfreezeApp(pkg)
            logShizukuFailure(action.group.name, pkg, result)
            if (result.isFailure || shizukuManager.isAppFrozen(pkg) != action.freeze) {
                batch.failed.add(pkg)
            } else {
                (if (action.freeze) batch.frozen else batch.unfrozen).incrementAndGet()
            }
        }
        if (!action.freeze && AppSettings.shouldUseLauncherSafeMode(context)) {
            for (pkg in packages) {
                if (!current()) break
                change(pkg)
                delay(LAUNCHER_SAFE_UNFREEZE_DELAY_MS)
            }
        } else {
            val sem = Semaphore(FREEZE_CONCURRENCY)
            coroutineScope {
                packages.map { pkg -> async { sem.withPermit { change(pkg) } } }.awaitAll()
            }
        }
    }

    /** Read again under the lock. A queued ON callback must never thaw apps after a drop. */
    suspend fun reconcile(explicit: Boolean = false, boot: Boolean = false) = withContext(Dispatchers.IO) {
        app.groupOpMutex.withLock {
            if (!ready() || (!explicit && paused.value)) return@withLock
            val expected = vpnClientManager.refreshVpnState() ?: return@withLock
            val started = System.currentTimeMillis()
            val batch = Batch()
            fun current() = (explicit || !paused.value) &&
                shizukuManager.status.value == ShizukuStatus.READY &&
                vpnClientManager.refreshVpnState() == expected

            val completed = GroupPolicy.apply(expected.active, boot, ::current) {
                // Never delay freezing VPN-only apps during an aborted connection.
                // Only postpone restoring local notifications until preparation ends.
                if (it.freeze || expected.active || !preparing) changeGroup(it, batch, ::current)
            }
            bumpVersion()
            emitBenchmark(batch.frozen.get(), batch.unfrozen.get(), started)
            if (!completed) return@withLock
            syncState()
            _problems.value = batch.failed.sorted()
            if (problems.value.isNotEmpty()) {
                AppLogger.i(TAG, "Group rule failures: ${problems.value.size}, VPN active=${expected.active}")
            }
            app.alerts.report(expected, problems.value)
            if (!expected.active && !preparing) freezeSelectedVpnClientIfNeeded()
        }
    }

    private fun emitBenchmark(frozen: Int, unfrozen: Int, startMs: Long) {
        if (frozen == 0 && unfrozen == 0) return
        val secs = (System.currentTimeMillis() - startMs) / 1000.0
        val formattedSecs = "%.1f".format(secs)
        val msg = when {
            frozen > 0 && unfrozen > 0 ->
                "Заморожено $frozen, разморожено $unfrozen за $formattedSecs с"
            frozen > 0 -> "Заморожено $frozen за $formattedSecs с"
            else -> "Разморожено $unfrozen за $formattedSecs с"
        }
        AppLogger.i(TAG, msg)
        _benchmark.tryEmit(msg)
    }

    private suspend fun waitForVpnOff(timeoutMs: Long): Boolean {
        val steps = (timeoutMs / 200).toInt()
        repeat(steps) {
            delay(200)
            if (vpnClientManager.refreshVpnState()?.active == false) return true
        }
        return false
    }

    private suspend fun waitForVpnOn(timeoutMs: Long): Boolean {
        val steps = (timeoutMs / 200).toInt()
        repeat(steps) {
            delay(200)
            if (vpnClientManager.refreshVpnState()?.active == true) return true
        }
        return false
    }

    private suspend fun freezeSelectedVpnClientIfNeeded() {
        val client = AppSettings.loadSelectedVpnClient(context)
        if (!shouldFreezeClientInIdle(client.packageName)) return
        if (!shizukuManager.awaitUserService(500)) return
        val result = shizukuManager.freezeApp(client.packageName)
        logShizukuFailure("freezeSelectedVpnClientIfNeeded.freezeApp", client.packageName, result)
    }

    private fun logShizukuFailure(op: String, packageName: String, result: Result<Unit>) {
        if (result.isFailure) {
            AppLogger.e(TAG, "$op failed for package=$packageName", result.exceptionOrNull())
        }
    }

    private fun shouldFreezeClientInIdle(packageName: String): Boolean =
        packageName.isNotBlank() && VpnClientControls.getControlForPackage(packageName).freezeInIdle

    private companion object {
        private const val TAG = "StealthOrchestrator"
        // Cap on concurrent Shizuku IPC calls during group freeze/unfreeze.
        // On Honor MagicOS parallel disable-user emits a flood of PACKAGE_REMOVED
        // broadcasts that overwhelms the stock launcher's grid repaint — 4 was
        // observed to ANR the launcher on 50+ apps (ealos fork, v0.1.4). The
        // v0.1.5 binder path removes the shell-timeout class of failures but
        // not the broadcast-storm class, so parallelism stays low.
        const val FREEZE_CONCURRENCY = 2

        // Hard ceiling for the entire enable/disable operation. Realistic budget:
        // freezeGroup ~5 s (binder calls finish in <200 ms each, semaphore=2),
        // startVPN 1–3 s, waitForVpnOn up to 10 s ≈ 20 s typical.
        // 45 s covers slow OEMs + a couple of stuck binder calls hitting their 5 s
        // BINDER_OP_TIMEOUT_MS cap, while still bailing before the user reaches for
        // force-stop. If we hit this ceiling something is genuinely broken (Shizuku
        // wedged, VPN client unresponsive) — no point waiting longer.
        const val TOTAL_OP_TIMEOUT_MS = 45_000L

        // Same ceiling for MANUAL clients (Hiddify, AmneziaWG without API control, etc.)
        // — the user has to open the VPN UI and tap "Connect" themselves, which can
        // realistically take up to a minute on cold-start (server selection, handshake).
        // 120 s leaves a buffer for slow OEMs without making the user wait absurdly long
        // before a timeout is surfaced.
        const val MANUAL_TOTAL_OP_TIMEOUT_MS = 120_000L

        // waitForVpnOn timeout for clients we control via API (start/stop intent or
        // toggle). VPN should be up within seconds; 10 s covers slow handshakes.
        private const val AUTO_VPN_WAIT_MS = 10_000L

        // waitForVpnOn timeout for MANUAL clients — the user has to connect the VPN
        // themselves. 90 s is the budget to open the client, pick a server, tap Connect
        // and finish the handshake. Total enable() ceiling (MANUAL_TOTAL_OP_TIMEOUT_MS)
        // is sized to absorb this on top of freeze time.
        private const val MANUAL_VPN_WAIT_MS = 90_000L

        private const val VPN_OFF_WAIT_AFTER_API_STOP_MS = 3_000L
        private const val VPN_OFF_WAIT_AFTER_DUMMY_MS = 2_000L
        private const val VPN_OFF_WAIT_AFTER_FORCE_STOP_MS = 2_000L

        // Launcher-safe profile: serialize mass-unfreeze to avoid duplicate launcher icons.
        const val LAUNCHER_SAFE_UNFREEZE_DELAY_MS = 180L
    }
}

enum class StealthState {
    DISABLED,
    ENABLING,
    ENABLED,
    DISABLING,
    UNFREEZING
}


