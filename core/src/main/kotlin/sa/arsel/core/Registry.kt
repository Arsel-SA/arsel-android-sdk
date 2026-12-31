package sa.arsel.core

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import sa.arsel.core.inapp.InAppController
import sa.arsel.core.inapp.InAppPresenter
import sa.arsel.core.inbox.InboxEngine
import sa.arsel.core.internal.EventController
import sa.arsel.core.internal.ForegroundWatcher
import sa.arsel.core.internal.InstallTracker
import sa.arsel.core.internal.PushController
import sa.arsel.core.internal.SessionTracker
import sa.arsel.core.log.ArselLog
import sa.arsel.core.model.DeviceInfo
import sa.arsel.core.net.RequestQueue
import sa.arsel.core.state.StateManager
import sa.arsel.core.store.ArselStore
import java.io.File

/**
 * Lightweight service locator (no Hilt/Koin forced on hosts) — the Klaviyo-style Registry.
 * Built once by [Arsel.initialize]. The API client itself is not held here: the durable queue
 * is drained by a WorkManager worker that rebuilds it from persisted config.
 */
internal object Registry {
    @Volatile
    var initialized: Boolean = false
        private set

    lateinit var appContext: Context
        private set
    lateinit var config: ArselConfig
        private set
    lateinit var log: ArselLog
        private set
    lateinit var store: ArselStore
        private set
    lateinit var state: StateManager
        private set
    lateinit var queue: RequestQueue
        private set
    lateinit var controller: PushController
        private set
    lateinit var events: EventController
        private set
    lateinit var sessions: SessionTracker
        private set
    lateinit var installs: InstallTracker
        private set

    lateinit var inApp: InAppController
        private set
    lateinit var inbox: InboxEngine
        private set
    lateinit var scope: CoroutineScope
        private set

    @Volatile
    private var inAppFetchDeferred = false

    @Synchronized
    fun init(
        context: Context,
        cfg: ArselConfig,
    ) {
        if (initialized) {
            log.w("Arsel.initialize called more than once — ignoring.")
            return
        }
        appContext = context.applicationContext
        config = cfg
        log = ArselLog(cfg.logLevel)
        store = ArselStore(appContext)
        // Before anything can mint: the first read of either identity accessor erases the
        // difference between a first install and an SDK upgrade.
        val alreadyInstalled = store.hasDeviceIdentity
        // Persist config so PushSyncWorker can rebuild the API client after a cold restart.
        store.baseUrl = cfg.baseUrl
        store.clientKey = cfg.clientKey
        store.networkTimeoutMs = cfg.networkTimeoutMs
        store.logLevel = cfg.logLevel
        state = StateManager(store)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        queue = RequestQueue(appContext, store)
        controller =
            PushController(appContext, cfg, state, queue, scope, log) {
                Arsel.fcmBridge?.requestCurrentToken() != null
            }
        inApp = InAppController(cfg.clientKey, store, queue::enqueue, scope, log, onSecretRefused = { controller.syncDeviceState() })
        // The observer is passed into the constructor rather than attached later: Registry.init
        // fires the cold-start session below, BEFORE Arsel.initialize returns, so anything wired
        // from outside would miss the first arsel.session_start of every cold start.
        events = EventController(state, store, queue::enqueue, log, inApp::onEvent)
        sessions = SessionTracker(store, events)
        installs =
            InstallTracker(store, events, { DeviceInfo.appVersion(appContext) }, BuildConfig.SDK_VERSION)
        // Before anything reads the anonymous id or the cached in-app messages.
        runCatching { if (store.repairIdentity() || store.inAppNotBeforeMs == ArselStore.IAM_HELD) queue.scheduleDrain() }
            .onFailure { log.w("identity repair failed", it) }
        val mainThread = Handler(Looper.getMainLooper())
        inbox =
            InboxEngine(
                Arsel.inbox,
                store,
                File(appContext.noBackupFilesDir, "arsel_inbox.json"),
                scope,
                log,
                { mainThread.post(it) },
                controller::syncDeviceState,
                queue::scheduleInboxSync,
            )
        Arsel.inbox.engine = inbox
        initialized = true
        watchForeground()
        // Ahead of the first session, so the install leads the timeline.
        runCatching { installs.reportIfNew(alreadyInstalled) }
            .onFailure { log.w("install report failed", it) }
        // A push, a scheduled job or a boot broadcast also cold-starts the process, with nobody
        // looking at it. Initialized from Application.onCreate, the watcher opens the session when
        // the first Activity starts; this covers a host that initializes once one is already up.
        val visible = isProcessInForeground()
        inAppFetchDeferred = !visible
        if (visible) {
            runCatching { sessions.onForeground() }
                .onFailure { log.w("session start failed", it) }
            inbox.onForeground()
        }
        runCatching { inApp.start(refresh = visible) }
            .onFailure { log.w("in-app start failed", it) }
    }

    /** Messages waited for this. A process nobody is looking at leaves the fetch to the first foreground. */
    fun refreshMessages() {
        if (!initialized || inAppFetchDeferred) return
        inApp.refresh(force = true)
        inbox.sync(InboxEngine.Reason.CHANGED)
    }

    private fun isProcessInForeground(): Boolean =
        runCatching {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }.getOrDefault(false)

    /**
     * Best-effort: a host whose application context is not an [Application] (a heavily wrapped
     * ContentProvider context, some instrumentation setups) simply loses permission polling rather
     * than the SDK.
     */
    private fun watchForeground() {
        val application = appContext as? Application
        if (application == null) {
            log.w("application context is not an Application — permission changes will not be polled")
            return
        }
        val watcher =
            ForegroundWatcher(
                clock = System::currentTimeMillis,
                onForeground = {
                    controller.syncDeviceState()
                    inbox.onForeground()
                    val opened =
                        runCatching { sessions.onForeground() }
                            .onFailure { log.w("session start failed", it) }
                            .getOrDefault(false)
                    // A process started in the background skipped the fetch in init. A new session
                    // makes up for it through its session_start; a resumed one emits none.
                    if (inAppFetchDeferred) {
                        inAppFetchDeferred = false
                        if (!opened) runCatching { inApp.refresh() }.onFailure { log.w("in-app refresh failed", it) }
                    }
                },
                onBackground = {
                    runCatching { sessions.onBackground() }.onFailure { log.w("session end failed", it) }
                },
            )
        watcher.attach(application)

        // Wired only where a real Application exists: without lifecycle callbacks there is no way
        // to know the top Activity, and drawing into a stale one is worse than not drawing. In-app
        // then stays inert rather than crashing.
        val presenter =
            InAppPresenter(
                inApp,
                { watcher.currentActivity },
                log,
                scope,
                // Named: the last parameter is `clock`, so a trailing lambda here
                // would silently be offered as the clock instead.
                track = { name, properties -> events.track(name, properties) },
            )
        inApp.closeShown = presenter::closeForNextPerson
        inApp.presenter = presenter::present
    }
}
