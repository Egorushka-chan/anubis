package sgnv.anubis.app

import android.app.Application
import android.app.Activity
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import sgnv.anubis.app.service.ProtectionAlerts
import sgnv.anubis.app.service.ProtectionActionActivity
import sgnv.anubis.app.service.StealthWidgetProvider
import sgnv.anubis.app.service.StealthTileService
import sgnv.anubis.app.shizuku.ShizukuStatus
import org.lsposed.hiddenapibypass.HiddenApiBypass
import sgnv.anubis.app.data.db.AppDatabase
import sgnv.anubis.app.data.backup.ImportSettings
import sgnv.anubis.app.settings.AppSettings
import sgnv.anubis.app.data.repository.AppRepository
import sgnv.anubis.app.service.StealthOrchestrator
import sgnv.anubis.app.shizuku.ShizukuManager
import sgnv.anubis.app.util.AppLogger
import sgnv.anubis.app.vpn.VpnClientManager

class AnubisApp : Application() {

    val alerts by lazy { ProtectionAlerts(this) }
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
    lateinit var shizukuManager: ShizukuManager
        private set

    // Process-wide singletons so MainViewModel and VpnMonitorService share the same
    // state (_vpnActive, StealthState). Previously each had its own VpnClientManager/
    // orchestrator, so the service could freeze groups on VPN drop but couldn't sync
    // the orchestrator's _state — UI stayed "защита активна" while VPN was actually down.
    val vpnClientManager: VpnClientManager by lazy {
        VpnClientManager(this, shizukuManager)
    }
    val appRepository: AppRepository by lazy {
        AppRepository(database.managedAppDao(), this)
    }
    val orchestrator: StealthOrchestrator by lazy {
        StealthOrchestrator(this, shizukuManager, vpnClientManager, appRepository)
    }

    /**
     * App-wide mutex for mass freeze/unfreeze operations. Prevents duplicate work when
     * Orchestrator (invoked by UI toggle) and VpnMonitorService (invoked by VPN network
     * callback) try to freeze/unfreeze the same groups in parallel. The second path
     * acquires the lock after the first completes, sees everything already in the
     * target state, and returns without doing any work.
     */
    val groupOpMutex: Mutex = Mutex()

    /**
     * Process-wide scope for orchestrator work that must outlive any single suspension
     * point. Used so enable()/disable() can launch the freeze/VPN sequence in a detached
     * Job and wait via job.join() with a hard timeout — if the underlying binder hangs,
     * the user-facing state recovers even though the orphan continues running until
     * the binder eventually returns.
     */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var previousUncaughtExceptionHandler: Thread.UncaughtExceptionHandler? = null

    private val foreground = MutableStateFlow(false)

    // Android can silently reject startActivity when the manual client covers us.
    // Keep the target frozen until a user-visible activity can perform the launch.
    suspend fun awaitLaunchWindow(): Boolean {
        if (foreground.value) return true
        val network = vpnClientManager.refreshVpnState() ?: return false
        alerts.promptReturn()
        return try {
            withTimeoutOrNull(90_000) {
                combine(foreground, vpnClientManager.snapshot, shizukuManager.status) { visible, vpn, access ->
                    when {
                        vpn != network || access != ShizukuStatus.READY -> false
                        visible -> true
                        else -> null
                    }
                }.first { it != null }
            } == true
        } finally {
            alerts.clearReturn()
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        installCrashLoggingHandler()
        AppLogger.i(TAG, APP_START_LOG_MESSAGE)

        // Resolve an interrupted import before any component reads the VPN settings.
        val prefs = AppSettings.prefs(this)
        if (prefs.contains(ImportSettings.PENDING)) {
            runBlocking(Dispatchers.IO) { ImportSettings.recover(prefs, database.managedAppDao()) }
        }

        // Required on Android 9+ to reflect into @hide IPackageManager / IActivityManager
        // methods used by the binder-based freeze path in ShizukuManager.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.addHiddenApiExemptions("L")
        }

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var resumed = 0
            // Notification actions must not release a pending app launch.
            override fun onActivityResumed(activity: Activity) {
                if (activity !is ProtectionActionActivity) foreground.value = ++resumed > 0
            }
            override fun onActivityPaused(activity: Activity) {
                if (activity !is ProtectionActionActivity) foreground.value = --resumed > 0
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        createNotificationChannel()

        // Init Shizuku once — all components share this instance
        shizukuManager = ShizukuManager(packageManager)
        shizukuManager.startListening()

        // Start VPN monitoring at process level — VpnClientManager's NetworkCallback
        // and _vpnActive StateFlow are shared by UI and VpnMonitorService.
        vpnClientManager.startMonitoringVpn()
        observeProtection()
    }

    // The service keeps the process alive. This is the single consumer of VPN,
    // Shizuku and pause changes, including the first snapshot after a restart.
    private fun observeProtection() {
        scope.launch {
            var wasReady = false
            shizukuManager.status.collectLatest { access ->
                // Initial binder delivery is asynchronous. A real loss after READY
                // must alert immediately, even while package calls are still running.
                if (!wasReady && access != ShizukuStatus.READY) delay(1_500)
                wasReady = access == ShizukuStatus.READY
                alerts.accessChanged(access)
                if (!wasReady) alerts.clearFailures()
                StealthTileService.refresh(this@AnubisApp)
            }
        }
        scope.launch {
            combine(vpnClientManager.snapshot, shizukuManager.status, orchestrator.paused) {
                network, access, paused -> Triple(network, access, paused)
            }.conflate().collect { (network, access, paused) ->
                try {
                    orchestrator.syncState()
                    if (network != null && access == ShizukuStatus.READY && !paused) {
                        orchestrator.reconcile()
                    } else {
                        alerts.clearFailures()
                    }
                    StealthWidgetProvider.updateAllWidgets(this@AnubisApp)
                    StealthTileService.refresh(this@AnubisApp)
                    if (network?.active == true && access == ShizukuStatus.READY) {
                        scope.launch { vpnClientManager.detectActiveVpnClient() }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Could not apply VPN state", e)
                }
            }
        }
    }

    override fun onTerminate() {
        shizukuManager.stopListening()
        shizukuManager.unbindUserService()
        super.onTerminate()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VPN Stealth Monitor",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Мониторинг состояния VPN и замороженных приложений"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun installCrashLoggingHandler() {
        if (previousUncaughtExceptionHandler != null) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        previousUncaughtExceptionHandler = previous
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            AppLogger.e(
                TAG,
                "FATAL: Uncaught exception on thread=${thread.name}",
                throwable
            )
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        const val CHANNEL_ID = "anubis_monitor"
        private const val TAG = "AnubisApp"
        private const val APP_START_LOG_MESSAGE = "Start"
    }
}
