package sa.arsel.core.internal

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import sa.arsel.core.ArselConfig
import sa.arsel.core.log.ArselLog
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.DeviceInfo
import sa.arsel.core.model.DeviceSnapshot
import sa.arsel.core.model.EngagementRecord
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.net.RequestQueue
import sa.arsel.core.net.TokenRefreshWorker
import sa.arsel.core.state.StateManager
import sa.arsel.core.store.ArselStore
import java.util.UUID

/**
 * Builds and enqueues the public device calls. Every path is keyed by the opaque
 * [ArselConfig.clientKey] (never a raw orgId) and every device is identified by its
 * `installationId` — the backend's natural key, stable across FCM token rotations.
 *
 * Nothing here writes registration bookkeeping: `commitHash` rides along on the
 * [QueuedRequest] and are applied by the drain only against a confirmed 2xx.
 */
internal class PushController(
    private val context: Context,
    private val config: ArselConfig,
    private val state: StateManager,
    private val queue: RequestQueue,
    private val scope: CoroutineScope,
    private val log: ArselLog,
    /** Re-asks the push provider for a token. False when the app has none. See [syncDeviceState]. */
    private val requestPushToken: () -> Boolean = { false },
) {
    /** Serialises registration so two triggers cannot each burn a single-use contact token. */
    private val registrationMutex = Mutex()

    private val engagements = EngagementBatcher(scope, log, ::postEngagements)

    private fun base(): String = "/api/v1/orgs/${config.clientKey}/push"

    /**
     * Report whatever has changed since the backend last confirmed this device: a token rotation, a
     * permission flip, a new locale or app version. Cheap and idempotent — safe on every foreground.
     */
    fun syncDeviceState() {
        launchGuarded("device state sync") {
            // The fetch at initialize() is one-shot and fails on a cold start with no network.
            // FCM only calls onNewToken when a token is *created*, so an app that already had
            // one — the usual case when an existing Firebase app adopts this SDK — never gets a
            // second chance and stays silently unreachable. Foreground is that second chance.
            if (state.pushToken == null && tokenArrives()) return@launchGuarded // setPushToken reports it
            val device = DeviceInfo.collect(context, state.notificationPermissionRequested)
            // Register mints the device secret, and is the only call that rebinds the contact after
            // a logout.
            if (state.needsRegistration()) {
                register(force = false)
                return@launchGuarded
            }
            if (state.hasReportedCurrentState(device)) return@launchGuarded
            enqueueStateReport(device)
        }
    }

    /**
     * The inbox and in-app messages need a registration and no push token, so a phone without one
     * registers too. Where a token is on its way it gets a moment, so that one registration carries both.
     * Not on a phone that registered without one before: a logout there should not take seconds.
     */
    private suspend fun tokenArrives(): Boolean {
        if (!state.needsRegistration() || state.registeredWithoutToken) {
            requestPushToken()
            return false
        }
        var hasProvider = true
        return withTimeoutOrNull(TOKEN_WAIT_MS) {
            TokenRefreshWorker.tokens
                .onSubscription {
                    hasProvider = requestPushToken()
                    if (!hasProvider) emit(false)
                }.first()
        } != null && hasProvider
    }

    /** Register unconditionally. */
    fun registerNow(): Job = launchGuarded("registration") { register(force = true) }

    /**
     * The same device once more, for its push address only. It names no person unless a registration is due
     * anyway: the server would move a device the app's own backend linked to the anonymous contact.
     */
    fun registerAgain(): Job = launchGuarded("registration") { register(force = true, keepsContact = true) }

    /** Keep the push token alive on a phone nobody opens the app on. Not for somebody who opted out. */
    fun keepTokenFresh() {
        launchGuarded("token refresh scheduling") {
            if (state.optedOut) queue.cancelTokenRefresh() else queue.scheduleTokenRefresh()
        }
    }

    /** Durable, non-resurrectable opt-out. */
    fun unsubscribe() {
        engagements.flushNow()
        queue.enqueue(
            request(
                "${base()}/subscriptions/unsubscribe",
                PushBodies.unsubscribe(state.installationId),
                dedupeKey = DEDUPE_UNSUBSCRIBE,
                authMode = AuthMode.DEVICE,
            ).copy(person = state.anonymousId),
        )
        queue.cancelTokenRefresh()
    }

    fun engagement(record: EngagementRecord) {
        engagements.add(record)
    }

    /**
     * Push everything coalescing or queued at the backend now, rather than on the batcher's window
     * and WorkManager's own schedule. For QA harnesses and for an integrator verifying setup — the
     * normal path needs no prompting.
     */
    fun flushNow() {
        engagements.flushNow()
        queue.scheduleDrain()
    }

    // --- registration ---

    private suspend fun register(
        force: Boolean,
        keepsContact: Boolean = false,
    ) = registrationMutex.withLock {
        val device = DeviceInfo.collect(context, state.notificationPermissionRequested)
        if (!force && !state.needsRegistration() && state.hasReportedCurrentState(device)) return@withLock

        // Asked in here: a logout a moment ago has to be in the body, or this would replace its registration.
        val person = state.anonymousId.takeIf { !keepsContact || state.needsRegistration() }
        // Registration is the one call that cannot present a device secret: it is what mints it.
        queue.enqueue(
            request(
                "${base()}/subscriptions",
                PushBodies.register(
                    state.installationId,
                    state.pushToken,
                    person,
                    device,
                ),
                dedupeKey = DEDUPE_REGISTER,
                authMode = AuthMode.NONE,
                commitHash = state.currentDeviceHash(device),
            ),
        )
        log.d("register enqueued")
    }

    // --- device state ---

    private fun enqueueStateReport(device: DeviceSnapshot) {
        queue.enqueue(
            request(
                "${base()}/subscriptions/state",
                PushBodies.state(state.installationId, state.pushToken, device),
                dedupeKey = DEDUPE_STATE,
                authMode = AuthMode.DEVICE,
                commitHash = state.currentDeviceHash(device),
            ),
        )
        log.d("device state report enqueued")
    }

    // --- engagements ---

    private fun postEngagements(records: List<EngagementRecord>) {
        val body = PushBodies.engagements(state.installationId, records)

        // Enqueued on the calling thread, which for a tap or a dismissal is the main one. That is
        // the deliberate trade: the write is a single SharedPreferences commit, and handing it to a
        // background dispatcher would race the death of the trampoline Activity or the broadcast
        // receiver that raised the signal — losing the very events with no second chance to observe.
        //
        // No dedupe key: batches accumulate, and a shared key would let a later batch evict an
        // earlier one that is still holding the only copy of those signals.
        queue.enqueue(
            request("${base()}/engagements", body, dedupeKey = null, authMode = AuthMode.DEVICE),
        )
    }

    // --- plumbing ---

    private fun launchGuarded(
        what: String,
        block: suspend () -> Unit,
    ): Job =
        scope.launch {
            runCatching { block() }.onFailure { log.w("$what failed", it) }
        }

    private fun request(
        path: String,
        body: JSONObject,
        dedupeKey: String?,
        authMode: AuthMode,
        commitHash: String? = null,
    ) = QueuedRequest(
        id = UUID.randomUUID().toString(),
        path = path,
        body = body.toString(),
        dedupeKey = dedupeKey,
        authMode = authMode,
        createdAtMs = System.currentTimeMillis(),
        commitHash = commitHash,
    )

    private companion object {
        const val DEDUPE_REGISTER = "register"
        const val DEDUPE_UNSUBSCRIBE = ArselStore.DEDUPE_UNSUBSCRIBE
        const val DEDUPE_STATE = "state"
        const val TOKEN_WAIT_MS = 5_000L
    }
}
