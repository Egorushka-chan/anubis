package sgnv.anubis.app.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import sgnv.anubis.app.AnubisApp
import sgnv.anubis.app.BuildConfig
import sgnv.anubis.app.R
import sgnv.anubis.app.data.backup.BackupRepository
import sgnv.anubis.app.data.backup.ImportMode
import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.data.model.InstalledAppInfo
import sgnv.anubis.app.data.model.ManagedApp
import sgnv.anubis.app.data.model.NetworkInfo
import sgnv.anubis.app.data.model.nextGroup
import sgnv.anubis.app.policy.FreezeSafetyPolicy
import sgnv.anubis.app.service.FreezeConfirmation
import sgnv.anubis.app.service.GroupRemoval
import sgnv.anubis.app.service.RemovalChoice
import sgnv.anubis.app.service.RemovalPrompt
import sgnv.anubis.app.service.ShortcutActivity
import sgnv.anubis.app.service.StealthState
import sgnv.anubis.app.service.StealthVpnService
import sgnv.anubis.app.service.VpnMonitorService
import sgnv.anubis.app.settings.AppSettings
import sgnv.anubis.app.settings.HomeSortMode
import sgnv.anubis.app.shizuku.ShizukuStatus
import sgnv.anubis.app.shizuku.shizukuUnavailableMessageRes
import sgnv.anubis.app.update.UpdateChecker
import sgnv.anubis.app.update.UpdateInfo
import sgnv.anubis.app.vpn.SelectedVpnClient
import sgnv.anubis.app.vpn.VpnClientType
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import androidx.core.graphics.createBitmap
import androidx.core.content.edit
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.graphics.drawable.AdaptiveIconDrawable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import org.json.JSONObject
import java.net.URL
import sgnv.anubis.app.util.AppLogger
import sgnv.anubis.app.ui.util.renderToBitmap

private const val TAG = "MainViewModel"

private const val METADATA_URL = "https://ipinfo.io/json"

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as AnubisApp
    val shizukuManager = app.shizukuManager
    private val vpnClientManager = app.vpnClientManager
    private val repository = app.appRepository
    private val orchestrator = app.orchestrator
    private val backupRepository = BackupRepository(AppSettings.prefs(app), app.database)

    val stealthState: StateFlow<StealthState> = orchestrator.state
    val lastError: StateFlow<String?> = orchestrator.lastError
    val vpnSnapshot = vpnClientManager.snapshot
    val vpnActive: StateFlow<Boolean> = vpnClientManager.vpnActive
    val activeVpnClient: StateFlow<VpnClientType?> = vpnClientManager.activeVpnClient
    val activeVpnPackage: StateFlow<String?> = vpnClientManager.activeVpnPackage
    val shizukuStatus: StateFlow<ShizukuStatus> = shizukuManager.status
    val frozenVersion: StateFlow<Long> = orchestrator.frozenVersion
    val cancellable: StateFlow<Boolean> = orchestrator.cancellable

    /** Cancel the currently running enable/disable, if any. */
    fun cancelTransition() = orchestrator.cancelOngoing()

    /** Master pause: orchestrator stops reacting to external VPN-up/down (#145). */
    val paused: StateFlow<Boolean> = orchestrator.paused
    fun setPaused(value: Boolean) = orchestrator.setPaused(value)

    /** Sort order for app icons inside groups on HomeScreen (#56). */
    private val _homeSortMode = MutableStateFlow(HomeSortMode.load(application))
    val homeSortMode: StateFlow<HomeSortMode> = _homeSortMode
    fun setHomeSortMode(mode: HomeSortMode) {
        _homeSortMode.value = mode
        HomeSortMode.save(getApplication(), mode)
    }

    /** Easter-egg: "Заморожено N за X с" / "Разморожено ..." — direct pass-through. */
    val benchmark: SharedFlow<String> = orchestrator.benchmark

    val problems = orchestrator.problems
    val alertsEnabled = MutableStateFlow(app.alerts.enabled())

    fun refreshAlerts() {
        val wasEnabled = alertsEnabled.value
        alertsEnabled.value = app.alerts.enabled()
        if (!wasEnabled && alertsEnabled.value) {
            app.alerts.accessChanged(shizukuStatus.value)
            if (shizukuStatus.value == ShizukuStatus.READY) {
                vpnClientManager.snapshot.value?.let { app.alerts.report(it, problems.value) }
            }
        }
    }

    fun getVpnPermissionIntent(): Intent? =
        if (_selectedVpnClient.value.knownType == VpnClientType.KARING ||
            activeVpnClient.value == VpnClientType.KARING ||
            shizukuStatus.value != ShizukuStatus.READY) null
        else StealthVpnService.prepareVpn(getApplication())

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps

    // Home screen groups
    private val _localApps = MutableStateFlow<List<ManagedApp>>(emptyList())
    val localApps: StateFlow<List<ManagedApp>> = _localApps

    private val _localAutoUnfreezeApps = MutableStateFlow<List<ManagedApp>>(emptyList())
    val localAutoUnfreezeApps: StateFlow<List<ManagedApp>> = _localAutoUnfreezeApps

    private val _vpnOnlyApps = MutableStateFlow<List<ManagedApp>>(emptyList())
    private val _vpnAutoApps = MutableStateFlow<List<ManagedApp>>(emptyList())
    val vpnOnlyApps: StateFlow<List<ManagedApp>> = _vpnOnlyApps
    val vpnAutoApps: StateFlow<List<ManagedApp>> = _vpnAutoApps

    private val _launchVpnApps = MutableStateFlow<List<ManagedApp>>(emptyList())
    val launchVpnApps: StateFlow<List<ManagedApp>> = _launchVpnApps

    private val _selectedVpnClient = MutableStateFlow(SelectedVpnClient.fromKnown(VpnClientType.V2RAY_NG))
    val selectedVpnClient: StateFlow<SelectedVpnClient> = _selectedVpnClient

    private val _installedVpnClients = MutableStateFlow<List<VpnClientType>>(emptyList())
    val installedVpnClients: StateFlow<List<VpnClientType>> = _installedVpnClients

    private val _networkInfo = MutableStateFlow<NetworkInfo?>(null)
    val networkInfo: StateFlow<NetworkInfo?> = _networkInfo

    private val _networkLoading = MutableStateFlow(false)
    val networkLoading: StateFlow<Boolean> = _networkLoading

    private val _backgroundMonitoring = MutableStateFlow(false)
    val backgroundMonitoring: StateFlow<Boolean> = _backgroundMonitoring

    // Exposes issue #31 behavior to Compose settings UI.
    
    private val _launcherSafeMode = MutableStateFlow(false)
    val launcherSafeMode: StateFlow<Boolean> = _launcherSafeMode

    private val _dangerousAppWarning = MutableStateFlow<String?>(null)
    val dangerousAppWarning: StateFlow<String?> = _dangerousAppWarning

    /** Package pending confirmation for manual unfreeze under active VPN (issue #81). */
    private val _manualUnfreezeWarning = MutableStateFlow<String?>(null)
    val manualUnfreezeWarning: StateFlow<String?> = _manualUnfreezeWarning

    private val _updateInfo = MutableStateFlow<UpdateInfo?>(null)
    val updateInfo: StateFlow<UpdateInfo?> = _updateInfo

    private val _updateCheckEnabled = MutableStateFlow(true)
    val updateCheckEnabled: StateFlow<Boolean> = _updateCheckEnabled

    private val _updateIncludePrereleases = MutableStateFlow(false)
    val updateIncludePrereleases: StateFlow<Boolean> = _updateIncludePrereleases

    private val _journalEnabled = MutableStateFlow(AppLogger.isEnabled())
    val journalEnabled: StateFlow<Boolean> = _journalEnabled

    fun setJournalEnabled(enabled: Boolean) {
        _journalEnabled.value = enabled
        AppLogger.setEnabled(getApplication(), enabled)
    }

    private val _updateCheckInProgress = MutableStateFlow(false)
    val updateCheckInProgress: StateFlow<Boolean> = _updateCheckInProgress

    private val _resetCompleted = MutableSharedFlow<Int>()
    val resetCompleted: SharedFlow<Int> = _resetCompleted
    private val _unfreezeKeepGroupsCompleted = MutableSharedFlow<Int>()
    val unfreezeKeepGroupsCompleted: SharedFlow<Int> = _unfreezeKeepGroupsCompleted
    private val _toastMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastMessages: SharedFlow<String> = _toastMessages
    private val _importReport = MutableStateFlow<String?>(null)
    val importReport: StateFlow<String?> = _importReport
    fun dismissImportReport() { _importReport.value = null }

    init {
        // VpnClientManager is started in AnubisApp.onCreate — don't re-register here.
        refreshVpnClients()
        loadSelectedClient()
        loadInstalledApps()
        loadGroupedApps()
        observeVpnState()
        loadBackgroundMonitoring()
        loadLauncherSafeMode()
        checkDangerousApps()
        loadUpdateCheckPref()
        autoCheckForUpdates()
    }

    private fun observeVpnState() {
        viewModelScope.launch {
            vpnClientManager.vpnActive.collect {
                delay(500)
                refreshNetworkInfo()
            }
        }
    }

    fun toggleStealth(confirm: FreezeConfirmation) {
        if (!ensureShizukuReadyForAction()) return
        viewModelScope.launch {
            val network = vpnClientManager.refreshVpnState() ?: return@launch
            if (!network.active) {
                orchestrator.enable(_selectedVpnClient.value, confirm)
            } else {
                vpnClientManager.detectActiveVpnClient()
                val pkg = vpnClientManager.activeVpnPackage.value
                orchestrator.disable(AppSettings.loadSelectedVpnClient(app, pkg), pkg, network.handle)
            }
        }
    }

    fun launchWithVpn(packageName: String, confirm: FreezeConfirmation) {
        if (!ensureShizukuReadyForAction()) return
        viewModelScope.launch {
            orchestrator.launchWithVpn(packageName, _selectedVpnClient.value, confirm)
        }
    }

    fun launchLocal(packageName: String) {
        if (!ensureShizukuReadyForAction()) return
        viewModelScope.launch {
            vpnClientManager.refreshVpnState()
            vpnClientManager.detectActiveVpnClient()
            val pkg = vpnClientManager.activeVpnPackage.value
            orchestrator.launchLocal(packageName, AppSettings.loadSelectedVpnClient(app, pkg), pkg)
        }
    }

    fun toggleAppFrozen(packageName: String) {
        if (!ensureShizukuReadyForAction()) return
        viewModelScope.launch {
            orchestrator.toggleAppFrozen(packageName)
            loadGroupedApps()
        }
    }

    /**
     * Issue #81: ручная разморозка LOCAL-приложения при активном VPN — выстрел в ногу
     * (приложение получит реальный сетевой адрес через VPN). Перехватываем такой случай
     * подтверждающим диалогом; всё остальное (заморозка, или разморозка вне LOCAL/VPN OFF)
     * проходит без вопросов.
     */
    fun requestToggleAppFrozen(packageName: String) {
        if (!isAppFrozen(packageName) || !vpnActive.value) {
            toggleAppFrozen(packageName)
            return
        }
        val isLocalGroup = _localApps.value.any { it.packageName == packageName }
            || _localAutoUnfreezeApps.value.any { it.packageName == packageName }
        if (isLocalGroup) {
            _manualUnfreezeWarning.value = packageName
        } else {
            toggleAppFrozen(packageName)
        }
    }

    fun confirmManualUnfreeze() {
        val pkg = _manualUnfreezeWarning.value ?: return
        _manualUnfreezeWarning.value = null
        toggleAppFrozen(pkg)
    }

    fun dismissManualUnfreezeWarning() {
        _manualUnfreezeWarning.value = null
    }

    fun isAppFrozen(packageName: String): Boolean = shizukuManager.isAppFrozen(packageName)

    private val removal = GroupRemoval(
        repository, shizukuManager::appEnabled,
        vpnActive = { vpnClientManager.refreshVpnState()?.active },
        unfreeze = { pkg ->
            shizukuManager.refreshStatus()
            shizukuStatus.value == ShizukuStatus.READY && shizukuManager.unfreezeApp(pkg).isSuccess
        },
    )
    private val _pendingRemoval = MutableStateFlow<RemovalPrompt?>(null)
    internal val pendingRemoval: StateFlow<RemovalPrompt?> = _pendingRemoval

    fun removeFromGroup(packageName: String, expectedGroup: AppGroup? = null) =
        performRemoval { removal.request(packageName, expectedGroup) }

    internal fun dismissRemoval() { _pendingRemoval.value = null }

    internal fun confirmRemoval(prompt: RemovalPrompt, choice: RemovalChoice) {
        if (!_pendingRemoval.compareAndSet(prompt, null)) return
        performRemoval { removal.confirm(prompt, choice) }
    }

    private fun performRemoval(action: suspend () -> RemovalPrompt?) {
        viewModelScope.launch {
            try {
                val prompt = withContext(Dispatchers.IO) { app.groupOpMutex.withLock { action() } }
                if (prompt != null) {
                    _pendingRemoval.value = prompt
                    return@launch
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Group removal failed", e)
                _toastMessages.tryEmit(app.getString(R.string.group_removal_error))
            }
            loadInstalledApps()
            loadGroupedApps()
        }
    }

    private fun buildShortcutIcon(
        pm: PackageManager,
        sm: ShortcutManager,
        packageName: String
    ): Icon {
        val drawable = pm.getApplicationIcon(packageName)
        val visibleSize = maxOf(sm.iconMaxWidth, sm.iconMaxHeight).coerceAtLeast(1)

        return if (drawable is AdaptiveIconDrawable) {
            val extraInset = AdaptiveIconDrawable.getExtraInsetFraction()
            val fullSize = (visibleSize * (1f + 2f * extraInset))
                .roundToInt()
                .coerceAtLeast(1)

            val bmp = createBitmap(fullSize, fullSize)
            val canvas = Canvas(bmp)
            drawable.background?.let { bg ->
                bg.setBounds(0, 0, fullSize, fullSize)
                bg.draw(canvas)
            }
            drawable.foreground?.let { fg ->
                fg.setBounds(0, 0, fullSize, fullSize)
                fg.draw(canvas)
            }
            Icon.createWithAdaptiveBitmap(bmp)
        } else {
            val bmp = drawable.renderToBitmap(visibleSize, visibleSize)
            Icon.createWithBitmap(bmp)
        }
    }

    fun createShortcut(packageName: String) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val pm = app.packageManager
            val sm = app.getSystemService(ShortcutManager::class.java) ?: return@launch

            if (!sm.isRequestPinShortcutSupported) return@launch

            if (repository.getAppGroup(packageName) == null) {
                _toastMessages.tryEmit(app.getString(R.string.shortcut_app_not_managed, packageName))
                return@launch
            }
            val label = try {
                pm.getApplicationInfo(packageName, 0).loadLabel(pm).toString()
            } catch (e: Exception) { packageName }

            val icon = try {
                buildShortcutIcon(pm, sm, packageName)
            } catch (e: Exception) {
                Icon.createWithResource(app, android.R.drawable.sym_def_app_icon)
            }

            val intent = Intent(app, ShortcutActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(ShortcutActivity.EXTRA_PACKAGE, packageName)
            }

            val shortcutInfo = ShortcutInfo.Builder(app, "stealth_$packageName")
                .setShortLabel(label)
                .setLongLabel("$label (Stealth)")
                .setIcon(icon)
                .setIntent(intent)
                .build()

            sm.requestPinShortcut(shortcutInfo, null)
        }
    }

    internal data class Assignment(val packages: List<String>, val group: AppGroup, val showCount: Boolean) {
        val blocked = packages.filter { FreezeSafetyPolicy.decision(it) == FreezeSafetyPolicy.Decision.BLOCK }
        val clients = packages.filter { FreezeSafetyPolicy.decision(it) == FreezeSafetyPolicy.Decision.CONFIRM_VPN }
        val hasSafeApps = packages.size > blocked.size + clients.size
    }

    private val _pendingAssignment = MutableStateFlow<Assignment?>(null)
    internal val pendingAssignment: StateFlow<Assignment?> = _pendingAssignment

    fun cycleAppGroup(packageName: String, current: AppGroup?) {
        val next = current.nextGroup()
        if (next == null) removeFromGroup(packageName, current)
        else setAppGroup(packageName, next)
    }

    fun setAppGroup(packageName: String, group: AppGroup) =
        requestAssignment(Assignment(listOf(packageName), group, false))

    fun setAppsGroup(packages: Collection<String>, group: AppGroup) =
        requestAssignment(Assignment(packages.distinct(), group, true))

    private fun requestAssignment(request: Assignment) {
        if (request.blocked.isNotEmpty() || request.clients.isNotEmpty()) {
            _pendingAssignment.value = request
        } else {
            applyAssignment(request, vpnConfirmed = false)
        }
    }

    fun dismissAssignment() { _pendingAssignment.value = null }

    fun confirmAssignment(includeVpn: Boolean) {
        val request = _pendingAssignment.value ?: return
        dismissAssignment()
        applyAssignment(request, includeVpn)
    }

    private fun applyAssignment(request: Assignment, vpnConfirmed: Boolean) {
        viewModelScope.launch {
            val count = app.groupOpMutex.withLock {
                request.packages.count { pkg -> repository.setAppGroup(pkg, request.group, vpnConfirmed) }
            }
            if (count == 0) return@launch
            if (request.showCount) _toastMessages.tryEmit(app.getString(R.string.add_app_sheet_added_count, count))
            orchestrator.reconcile()
            loadInstalledApps()
            loadGroupedApps()
        }
    }

    /** Synchronous lookup against the in-memory installed-apps cache. */
    fun getAppGroup(packageName: String): AppGroup? =
        _installedApps.value.find { it.packageName == packageName }?.group

    fun autoSelectRestricted() {
        viewModelScope.launch {
            if (repository.autoSelectRestricted() > 0) orchestrator.reconcile()
            loadInstalledApps()
            loadGroupedApps()
        }
    }

    fun unfreezeAllAndClear() {
        if (!ensureShizukuReadyForAction()) return
        viewModelScope.launch {
            val allManaged = repository.getAllManagedPackages()
            var unfrozenCount = 0
            for (pkg in allManaged) {
                if (shizukuManager.isAppFrozen(pkg)) {
                    val result = shizukuManager.unfreezeApp(pkg)
                    if (result.isFailure) {
                        AppLogger.e(TAG, "unfreezeAllAndClear.unfreezeApp failed for package=$pkg", result.exceptionOrNull())
                    } else {
                        unfrozenCount++
                    }
                }
                repository.removeApp(pkg)
            }
            loadInstalledApps()
            loadGroupedApps()
            orchestrator.syncState()
            _resetCompleted.emit(unfrozenCount)
        }
    }

    /** Issues #142, #144: temporary mass-unfreeze that leaves group memberships intact.
     *  Useful for quick package updates or one-off use of a VPN_ONLY app without VPN —
     *  the next VPN state transition reapplies group rules. */
    fun unfreezeAllKeepGroups() {
        if (!ensureShizukuReadyForAction()) return
        viewModelScope.launch {
            val allManaged = repository.getAllManagedPackages()
            var unfrozenCount = 0
            for (pkg in allManaged) {
                if (shizukuManager.isAppFrozen(pkg)) {
                    val result = shizukuManager.unfreezeApp(pkg)
                    if (result.isFailure) {
                        AppLogger.e(TAG, "unfreezeAllKeepGroups.unfreezeApp failed for package=$pkg", result.exceptionOrNull())
                    } else {
                        unfrozenCount++
                    }
                }
            }
            loadInstalledApps()
            loadGroupedApps()
            orchestrator.syncState()
            _unfreezeKeepGroupsCompleted.emit(unfrozenCount)
        }
    }

    /** Emergency: scan PM for all user-disabled apps and unfreeze them.
     *  Covers the case when Anubis was reinstalled and DB is empty but apps are still frozen. */
    fun unfreezeAllUserDisabled() {
        if (!ensureShizukuReadyForAction()) return
        viewModelScope.launch {
            val pm = getApplication<Application>().packageManager
            val disabled = withContext(Dispatchers.IO) {
                pm.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS)
                    .filter { !it.enabled && (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
                    .map { it.packageName }
            }
            var unfrozenCount = 0
            for (pkg in disabled) {
                val result = shizukuManager.unfreezeApp(pkg)
                if (result.isFailure) {
                    AppLogger.e(TAG, "unfreezeAllUserDisabled.unfreezeApp failed for package=$pkg", result.exceptionOrNull())
                } else {
                    unfrozenCount++
                }
            }
            // Also clear DB so orchestrator state stays consistent
            for (pkg in repository.getAllManagedPackages()) {
                repository.removeApp(pkg)
            }
            loadInstalledApps()
            loadGroupedApps()
            orchestrator.syncState()
            _resetCompleted.emit(unfrozenCount)
        }
    }

    fun loadInstalledApps() {
        viewModelScope.launch { refreshInstalledAppsSync() }
    }

    /** Suspend version for pull-to-refresh: caller awaits completion, then dismisses the spinner. */
    suspend fun refreshInstalledAppsSync() {
        _installedApps.value = repository.getInstalledApps()
    }

    fun loadGroupedApps() {
        viewModelScope.launch {
            _localApps.value = repository.getAppsByGroup(AppGroup.LOCAL)
            _localAutoUnfreezeApps.value = repository.getAppsByGroup(AppGroup.LOCAL_AUTO_UNFREEZE)
            _vpnOnlyApps.value = repository.getAppsByGroup(AppGroup.VPN_ONLY)
            _vpnAutoApps.value = repository.getAppsByGroup(AppGroup.VPN_AUTO_UNFREEZE)
            _launchVpnApps.value = repository.getAppsByGroup(AppGroup.LAUNCH_VPN)
        }
    }

    fun selectVpnClient(client: SelectedVpnClient) {
        val persistedClient = AppSettings.loadSelectedVpnClient(getApplication(), client.packageName)
        _selectedVpnClient.value = client.copy(
            automationToken = client.automationToken ?: persistedClient.automationToken,
        )
        AppSettings.prefs(getApplication())
            .edit {
                putString(AppSettings.KEY_VPN_CLIENT_PACKAGE, client.packageName)
            }
    }

    fun updateSelectedVpnClientAutomationToken(token: String) {
        val normalizedToken = token.trim()
        val current = _selectedVpnClient.value
        AppSettings.setVpnClientAutomationToken(
            getApplication(),
            current.packageName,
            normalizedToken.takeIf { it.isNotEmpty() },
        )
        _selectedVpnClient.value = current.copy(
            automationToken = normalizedToken.takeIf { it.isNotEmpty() },
        )
    }

    fun isVpnClientEnabled(packageName: String): Boolean {
        return try {
            getApplication<Application>().packageManager.getApplicationInfo(packageName, 0).enabled
        } catch (e: Exception) { false }
    }

    fun setBackgroundMonitoring(enabled: Boolean) {
        AppSettings.prefs(app).edit { putBoolean(AppSettings.KEY_BACKGROUND_MONITORING, enabled) }
        applyBackgroundMonitoring(enabled)
    }

    private fun applyBackgroundMonitoring(enabled: Boolean) {
        _backgroundMonitoring.value = enabled
        if (enabled) {
            VpnMonitorService.start(app)
        } else {
            VpnMonitorService.stop(app)
        }
    }

    private fun loadBackgroundMonitoring() {
        val enabled = AppSettings.prefs(getApplication())
            .getBoolean(AppSettings.KEY_BACKGROUND_MONITORING, false)
        _backgroundMonitoring.value = enabled
        if (enabled) {
            VpnMonitorService.start(getApplication())
        }
    }

    fun setLauncherSafeMode(enabled: Boolean) {
        _launcherSafeMode.value = enabled
        AppSettings.prefs(getApplication())
            .edit {
                putBoolean(AppSettings.KEY_LAUNCHER_SAFE_MODE, enabled)
            }
    }

    private fun loadLauncherSafeMode() {
        _launcherSafeMode.value = AppSettings.shouldUseLauncherSafeMode(getApplication())
    }

    fun dismissDangerousAppWarning() {
        _dangerousAppWarning.value = null
    }

    private fun checkDangerousApps() {
        val dominated = mapOf(
            "ru.dahl.messenger" to "https://dontusetelega.lol/analysis"
        )
        val pm = getApplication<Application>().packageManager
        for ((pkg, url) in dominated) {
            try {
                pm.getApplicationInfo(pkg, 0)
                _dangerousAppWarning.value = url
                return
            } catch (_: Exception) {}
        }
    }

    fun requestShizukuPermission() {
        if (shizukuManager.isAvailable()) {
            shizukuManager.requestPermission()
        }
    }

    fun refreshNetworkInfo() {
        viewModelScope.launch {
            _networkLoading.value = true
            _networkInfo.value = fetchNetworkInfo()
            _networkLoading.value = false
        }
    }

    fun onResume() {
        vpnClientManager.startMonitoringVpn()
        shizukuManager.refreshStatus()
        if (shizukuManager.status.value == ShizukuStatus.READY) {
            shizukuManager.bindUserService()
        }
        vpnClientManager.refreshVpnState()
        orchestrator.syncState()
        refreshAlerts()
        refreshVpnClients()
        viewModelScope.launch { vpnClientManager.detectActiveVpnClient() }
        loadInstalledApps()
        loadGroupedApps()
    }

    private suspend fun fetchNetworkInfo(): NetworkInfo? = withContext(Dispatchers.IO) {
        // Two-pass HTTPS round-trip. The first pass warms up DNS resolution,
        // TCP handshake, TLS handshake, cert validation, and any OCSP lookup —
        // its timing is thrown away because on a cold connection it can clock
        // 5+ seconds and isn't representative of "ping". The second pass runs
        // through HttpURLConnection's keep-alive pool and reflects the real
        // round-trip time the user would experience in a browser, typically
        // 150–400 ms. TCP-only connects to anycast hosts looked technically
        // correct (1–5 ms to Cloudflare/Google PoPs) but matched neither user
        // expectation nor what VPN clients display.
        try {
            URL(METADATA_URL).readText()  // warm-up, result discarded
        } catch (_: Exception) {
            // If the warm-up fails we'll catch it again below; nothing to do here.
        }
        val timed = try {
            val start = System.nanoTime()
            val json = URL(METADATA_URL).readText()
            val pingMs = (System.nanoTime() - start) / 1_000_000
            val obj = JSONObject(json)
            NetworkInfo(
                ip = obj.optString("ip", "?"),
                country = obj.optString("country", ""),
                city = obj.optString("city", ""),
                org = obj.optString("org", ""),
                pingMs = pingMs
            )
        } catch (_: Exception) {
            null
        }
        if (timed != null) return@withContext timed
        // Fallback if ipinfo.io is unreachable — at least surface the public IP.
        try {
            val start = System.nanoTime()
            val ip = URL("https://api.ipify.org").readText().trim()
            val pingMs = (System.nanoTime() - start) / 1_000_000
            NetworkInfo(ip = ip, pingMs = pingMs)
        } catch (_: Exception) {
            null
        }
    }

    private fun refreshVpnClients() {
        _installedVpnClients.value = vpnClientManager.getInstalledClients()
    }

    private fun loadSelectedClient() {
        _selectedVpnClient.value = AppSettings.loadSelectedVpnClient(getApplication())
    }
    private fun loadUpdateCheckPref() {
        _updateCheckEnabled.value = UpdateChecker.isEnabled(getApplication())
        _updateIncludePrereleases.value = UpdateChecker.isIncludePrereleases(getApplication())
    }

    fun setUpdateCheckEnabled(enabled: Boolean) {
        _updateCheckEnabled.value = enabled
        UpdateChecker.setEnabled(getApplication(), enabled)
    }

    fun setUpdateIncludePrereleases(enabled: Boolean) {
        _updateIncludePrereleases.value = enabled
        UpdateChecker.setIncludePrereleases(getApplication(), enabled)
    }

    private fun autoCheckForUpdates() {
        if (!UpdateChecker.isEnabled(getApplication())) return
        viewModelScope.launch {
            delay(5000)
            val info = UpdateChecker.check(getApplication(), force = false) ?: return@launch
            if (UpdateChecker.shouldNotify(getApplication(), info)) {
                _updateInfo.value = info
            }
        }
    }

    fun checkForUpdatesNow() {
        viewModelScope.launch {
            _updateCheckInProgress.value = true
            val info = UpdateChecker.check(getApplication(), force = true)
            _updateCheckInProgress.value = false
            _updateInfo.value = info
        }
    }

    fun dismissUpdateDialog() { _updateInfo.value = null }

    fun skipCurrentUpdate() {
        _updateInfo.value?.let {
            UpdateChecker.skipVersion(getApplication(), it.latestVersion)
        }
        _updateInfo.value = null
    }

    override fun onCleared() {
        // VpnClientManager is a process-wide singleton in AnubisApp — don't stop it here.
        super.onCleared()
    }

    private fun ensureShizukuReadyForAction(): Boolean {
        val status = shizukuManager.status.value
        val messageRes = shizukuUnavailableMessageRes(status) ?: return true
        _toastMessages.tryEmit(getApplication<Application>().getString(messageRes))
        return false
    }

    fun exportConfig(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            try {
                val json = backupRepository.export(BuildConfig.VERSION_NAME)
                withContext(Dispatchers.IO) {
                    val out = app.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Не удалось открыть файл для записи")
                    out.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                }
                _toastMessages.tryEmit("Конфигурация экспортирована")
            } catch (e: Exception) {
                AppLogger.e(TAG, "exportConfig failed", e)
                _toastMessages.tryEmit("Ошибка экспорта: ${e.message ?: "неизвестно"}")
            }
        }
    }

    fun importConfig(uri: Uri, mode: ImportMode) {
        viewModelScope.launch {
            val json = try {
                withContext(Dispatchers.IO) {
                    val input = app.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Не удалось открыть файл для чтения")
                    input.use { it.bufferedReader(Charsets.UTF_8).readText() }
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "importConfig read failed", e)
                _toastMessages.tryEmit("Ошибка чтения файла: ${e.message ?: "неизвестно"}")
                return@launch
            }

            app.groupOpMutex.withLock { backupRepository.import(json, mode) }
                .onSuccess { result ->
                    val summary = "Импортировано: ${result.totalAppsAdded} приложений, ${result.settingsApplied} настроек"
                    if (result.warnings.isEmpty()) _toastMessages.tryEmit(summary)
                    else _importReport.value = summary + "\n\n" + result.warnings.joinToString("\n")

                    // Start or stop the service without writing the imported preferences again.
                    val prefs = AppSettings.prefs(app)
                    applyBackgroundMonitoring(prefs.getBoolean(AppSettings.KEY_BACKGROUND_MONITORING, false))

                    orchestrator.reconcile()
                    loadInstalledApps()
                    loadGroupedApps()
                    loadLauncherSafeMode()
                    loadSelectedClient()
                }
                .onFailure { error ->
                    AppLogger.e(TAG, "importConfig failed", error)
                    _importReport.value = "Ошибка импорта: ${error.message ?: "формат не распознан"}"
                }
        }
    }
}

