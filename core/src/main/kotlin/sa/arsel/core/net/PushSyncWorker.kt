package sa.arsel.core.net

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import org.json.JSONObject
import sa.arsel.core.Registry
import sa.arsel.core.internal.PushBodies
import sa.arsel.core.log.ArselLog
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.store.ArselStore
import java.util.UUID

/**
 * Drains the persisted request queue. Instantiated by WorkManager (so it runs even after the app
 * process was killed) and is independent of Registry for its own work — it rebuilds the [ApiClient]
 * from the config persisted in [ArselStore].
 *
 * Retry timing is [RetryPolicy]'s, persisted in the store — NOT WorkManager's. WorkManager's
 * backoff is reset by every `APPEND_OR_REPLACE` enqueue (see [RequestQueue]), so an app that kept
 * calling `track()` while rate-limited retried every ~10s forever. WorkManager still supplies the
 * wakeups; the persisted gate decides whether one does any network.
 *
 * What waits for the device (a refused registration, or a request with no secret to send it with) has
 * a wait of its own and is no failed drain: it never delays an event and never asks WorkManager for a
 * wakeup. It is looked at whenever something else causes a drain, such as the app being opened. The
 * server refuses a push token for as long as the organization has push switched off. The device then
 * registers without it, for the inbox and the in-app messages, and the token waits here.
 */
internal class PushSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val store = ArselStore(applicationContext)
        val baseUrl = store.baseUrl ?: return Result.success() // SDK not configured yet
        val log = ArselLog(store.logLevel)

        // Costs no network, and deliberately does not count as an attempt — abandonment is decided
        // on the failure path below, from drains that actually reached the server. Returning
        // retry() rather than success() keeps WorkManager waking us, so the queue still drains once
        // the gate expires even if nothing new is enqueued.
        val startedAt = System.currentTimeMillis()
        if (DrainPolicy.isGated(store.retryNotBeforeMs, startedAt)) {
            log.d("drain gated for ${store.retryNotBeforeMs - startedAt}ms more")
            return Result.retry()
        }

        val http = ApiClient(baseUrl, store.networkTimeoutMs, log)
        var requests = store.getRequests()
        if (requests.isEmpty()) return Result.success()

        // Ids to delete, never "what remains": anything enqueued while we were on the network must
        // survive the drain (see ArselStore.removeRequests).
        val settled = mutableSetOf<String>()
        var retry = false
        var retryAfterMs: Long? = null
        // The server answered a registration with 404, now or in a drain before this one, and the device
        // still needs it. Events name their person themselves and an opt-out has a rule of its own, so
        // both go on. The rest waits, or it would count for whoever the server still has this device as.
        var registrationRefused = false

        do {
            // Something waited for a secret, and a registration further down the queue brought one.
            var waiting = false
            var landed = false
            for (req in requests) {
                val isOptOut = req.dedupeKey == ArselStore.DEDUPE_UNSUBSCRIBE
                // An opt-out never runs out of time: dropped, the device would go on receiving pushes.
                if (!isOptOut && DrainPolicy.isExpired(req.createdAtMs, startedAt)) {
                    log.w("dropping request older than ${DrainPolicy.MAX_AGE_MS}ms: ${req.path}")
                    settled.add(req.id)
                    continue
                }
                var sent = req
                if (deviceWaits(store) && (req.id in store.refusedRequestIds || isRepeatedRepair(store, req))) {
                    // The push token waits. A logout or a lost secret does not have to.
                    val bare = withoutToken(req)
                    if (bare == null || !store.needsDevice || bare.id in store.refusedRequestIds || isRepeatedRepair(store, req)) {
                        if (req.authMode == AuthMode.NONE && store.needsDevice) registrationRefused = true
                        waiting = true
                        continue
                    }
                    sent = bare
                }
                if (isOptOut && isAheadOfItsPerson(store, req)) {
                    waiting = true
                    continue
                }
                if (isOptOut) settled += lateOptOuts(store)
                if (req.id in settled) continue
                if (registrationRefused && req.authMode != AuthMode.CLIENT_KEY && !isOptOut) continue

                val headers =
                    when (req.authMode) {
                        AuthMode.NONE -> emptyMap()

                        AuthMode.DEVICE -> {
                            // An opt-out the server has not answered yet is tried with a refused secret too.
                            val untriedOptOut = isOptOut && req.id !in store.refusedRequestIds
                            val secret = store.deviceSecret.takeIf { !store.secretRefused || untriedOptOut }
                            if (secret == null) {
                                // Only a registration brings one. Not asked for while one is queued or the
                                // last one brought nothing, or every drain would schedule the next.
                                waiting = true
                                if (!deviceWaits(store) && store.getRequests().none { it.authMode == AuthMode.NONE }) {
                                    requestReregistration(log)
                                }
                                continue
                            }
                            mapOf(ApiClient.HEADER_DEVICE_AUTH to secret)
                        }

                        // The publishable client key, known from config alone. Deliberately does NOT wait
                        // on registration: events must flow on a handset that never granted notification
                        // permission and so has no device secret at all.
                        AuthMode.CLIENT_KEY -> {
                            val clientKey = store.clientKey
                            if (clientKey.isNullOrBlank()) {
                                log.w("no client key configured — dropping event ${req.path}")
                                settled.add(req.id)
                                continue
                            }
                            mapOf(
                                ApiClient.HEADER_AUTHORIZATION to "${ApiClient.BEARER_PREFIX}$clientKey",
                                // The queue id doubles as the idempotency key: minted once at enqueue,
                                // persisted, so identical across every retry — closing the duplicate
                                // window between a server 2xx and the dequeue that never happened.
                                ApiClient.HEADER_IDEMPOTENCY_KEY to req.id,
                            )
                        }
                    }

                var response = http.post(req.path, currentBody(store, sent), headers, req.requiresDeviceAuth)
                if (req.authMode == AuthMode.NONE && response.code == HTTP_NOT_FOUND && sent === req && store.needsDevice) {
                    withoutToken(req)?.let {
                        sent = it
                        response = http.post(it.path, currentBody(store, it))
                    }
                }
                recordOutcome(store, req.path, response)
                when (response.result) {
                    ApiClient.Result.SUCCESS -> {
                        applyConfirmed(store, sent, response.body, log)
                        val isWhole = sent === req
                        if (isWhole) settled.add(req.id)
                        // Out of the store now, or another one asked for below would be taken for this one.
                        if (req.authMode == AuthMode.NONE && isWhole) store.removeRequests(setOf(req.id))
                        if (req.authMode == AuthMode.NONE && needsNewInstallation(store)) {
                            renewInstallation(store, http, sent, log)
                        }
                        when {
                            req.authMode == AuthMode.DEVICE -> store.deviceAccepted()
                            req.authMode != AuthMode.NONE -> Unit
                            store.deviceSecret == null || store.secretRefused -> store.deviceRefused(req.id, sent.id)
                            else -> {
                                landed = true
                                store.deviceNotBeforeMs = 0
                                store.refusedRequestIds = emptySet()
                                if (!isWhole) store.deviceRefused(req.id)
                                // One that [captureRegistration] asked for goes out in this drain too.
                                if (store.getRequests().any { it.dedupeKey == ArselStore.DEDUPE_UNSUBSCRIBE }) waiting = true
                                if (Registry.initialized) Registry.inbox.onRegistered()
                            }
                        }
                    }
                    ApiClient.Result.PERMANENT -> {
                        // A server that takes no registration without a token. The one with it stays.
                        if (sent !== req) {
                            store.deviceRefused(req.id, sent.id)
                            registrationRefused = true
                            continue
                        }
                        settled.add(req.id)
                        if (req.authMode == AuthMode.NONE) {
                            store.removeRequests(setOf(req.id))
                            store.deviceRefused()
                        }
                    }
                    ApiClient.Result.REAUTH -> {
                        val first = store.deviceRefusals == 0
                        store.deviceRefused(req.id)
                        if (ApiClient.isUnknownDevice(response)) {
                            // The secret stays until another one is in hand: the server never repeats it.
                            log.w("device refused — registering again")
                            store.secretRefused = true
                            store.lastRegisteredHash = null
                            // At once the first time. A server that refuses every secret it gives is asked
                            // at the pace of the device's own wait.
                            if (first) requestReregistration(log)
                        }
                    }
                    ApiClient.Result.RETRYABLE -> {
                        if (req.authMode == AuthMode.NONE && response.code == HTTP_NOT_FOUND) {
                            store.deviceRefused(req.id, sent.id)
                            registrationRefused = store.needsDevice
                            continue
                        }
                        retry = true
                        // Parsed all along; until now nothing read it, so a 429's Retry-After was
                        // discarded and WorkManager's fixed curve was all that happened.
                        retryAfterMs = response.retryAfterMs
                        // Stop the drain outright: WorkManager's backoff carries the wait, and
                        // continuing would let a later request overtake this one — the queue's
                        // oldest-first ordering guarantee, shared with the web SDK.
                        break
                    }
                }
            }
            requests = store.getRequests().filterNot { it.id in settled }
        } while (landed && waiting && !retry)

        store.removeRequests(settled)

        if (!retry) {
            store.consecutiveDrainFailures = 0
            store.retryNotBeforeMs = 0
            return Result.success()
        }

        val attempt = store.consecutiveDrainFailures + 1
        val waitMs = RetryPolicy.backoffMs(attempt, retryAfterMs)
        store.retryNotBeforeMs = System.currentTimeMillis() + waitMs

        if (DrainPolicy.hasExhaustedAttempts(attempt)) {
            // Abandon the wakeup chain, not the queue and not the wait: the gate above outlives
            // this worker, so the drain a later enqueue schedules still sits out `waitMs` before
            // touching the network. The counter resets because a chain that starts already
            // exhausted could never drain at all.
            store.consecutiveDrainFailures = 0
            log.w("drain abandoned after $attempt failures; queue kept for the next enqueue")
            return Result.failure()
        }

        store.consecutiveDrainFailures = attempt
        log.d("drain failed (attempt $attempt); next attempt in ${waitMs}ms")
        return Result.retry()
    }

    /**
     * An opt-out made after a logout the server has not confirmed: sent now, it would unsubscribe the
     * person who left. One made before the logout is theirs, and goes.
     */
    private fun isAheadOfItsPerson(
        store: ArselStore,
        optOut: QueuedRequest,
    ): Boolean = store.rebindPending && optOut.person == store.anonymousId

    /**
     * The device moved on before the last person's opt-out could go, and this person has one too: sent
     * now, both would count for this one.
     */
    private fun lateOptOuts(store: ArselStore): List<String> {
        val (own, others) =
            store.getRequests()
                .filter { it.dedupeKey == ArselStore.DEDUPE_UNSUBSCRIBE }
                .partition { it.person == store.anonymousId }
        return if (store.rebindPending || own.isEmpty()) emptyList() else others.map { it.id }
    }

    private fun deviceWaits(store: ArselStore): Boolean = DrainPolicy.isGated(store.deviceNotBeforeMs, System.currentTimeMillis())

    /**
     * The same registration for the inbox and in-app messages only, which the server also takes while
     * push is switched off. Null for anything that has no token to leave out. It commits no fingerprint:
     * the token is still to be reported.
     */
    private fun withoutToken(req: QueuedRequest): QueuedRequest? {
        if (req.authMode != AuthMode.NONE) return null
        val body = runCatching { JSONObject(req.body) }.getOrNull() ?: return null
        if (body.remove(PushBodies.FIELD_DEVICE_TOKEN) == null) return null
        return req.copy(id = "${req.id}:bare", body = body.toString(), commitHash = null)
    }

    /**
     * The server refused the secrets of the last registrations too, so another one can wait. A logout
     * cannot: it still has to move the device.
     */
    private fun isRepeatedRepair(
        store: ArselStore,
        req: QueuedRequest,
    ): Boolean = req.authMode == AuthMode.NONE && store.secretRefused && store.deviceRefusals > 1 && !store.rebindPending

    /** The body as queued, naming the installation this device is now (see [renewInstallation]). */
    private fun currentBody(
        store: ArselStore,
        req: QueuedRequest,
    ): String {
        if (req.authMode == AuthMode.CLIENT_KEY) return req.body
        val body = runCatching { JSONObject(req.body) }.getOrNull() ?: return req.body
        val id = store.installationId
        if (!body.has(PushBodies.FIELD_INSTALLATION_ID) || body.optString(PushBodies.FIELD_INSTALLATION_ID) == id) return req.body
        return body.put(PushBodies.FIELD_INSTALLATION_ID, id).toString()
    }

    private fun needsNewInstallation(store: ArselStore): Boolean =
        (store.deviceSecret == null || store.secretRefused) &&
            System.currentTimeMillis() - store.renewedAtMs !in 0 until RENEW_INTERVAL_MS

    /**
     * The registration went through and brought no secret: the server knows this installation, and
     * gives a secret only to one it does not. The same registration under a new id gets one. The
     * server moves the push token along and keeps an opt-out.
     *
     * Sent after [registration], never instead of it: the server puts a new installation on the
     * contact that already holds its push token, so without that step a device that logged out
     * would return to the previous person.
     */
    private fun renewInstallation(
        store: ArselStore,
        http: ApiClient,
        registration: QueuedRequest,
        log: ArselLog,
    ) {
        val id = UUID.randomUUID().toString()
        val body = JSONObject(registration.body).put(PushBodies.FIELD_INSTALLATION_ID, id)
        // A new installation needs its person, also when the weekly check asked for this one.
        if (!body.has(PushBodies.FIELD_ANONYMOUS_ID)) body.put(PushBodies.FIELD_ANONYMOUS_ID, store.anonymousId)
        val response = http.post(registration.path, body.toString())
        if (response.result != ApiClient.Result.SUCCESS) return
        val secret = runCatching { JSONObject(response.body.orEmpty()) }.getOrNull()?.readString(FIELD_DEVICE_SECRET) ?: return
        store.adoptInstallation(id, secret, System.currentTimeMillis())
        captureRegistration(store, registration.path, response.body, log)
        log.w("device secret was lost — registered as a new installation")
    }

    /**
     * Diagnostics only — `Arsel.diagnostics()` reads this, nothing branches on it. Written for
     * every outcome including success, because "the last call succeeded" is exactly the fact that
     * settles a "push isn't arriving" report in the field.
     */
    private fun recordOutcome(
        store: ArselStore,
        path: String,
        response: ApiClient.Response,
    ) {
        store.lastResponseCode = response.code
        store.lastResponsePath = path
        store.lastResponseAtMs = System.currentTimeMillis()
    }

    /**
     * Best-effort nudge. The drain often runs in a process where the host has already called
     * `initialize()`; when it has not, the next `initialize()` re-registers anyway because the
     * fingerprint was cleared.
     */
    private fun requestReregistration(log: ArselLog) {
        if (!Registry.initialized) return
        runCatching { Registry.controller.registerNow() }
            .onFailure { log.w("could not schedule re-registration", it) }
    }

    /** Static so the 2xx bookkeeping is assertable from a JVM test without a WorkManager worker. */
    internal companion object {
        /**
         * Registration bookkeeping is committed here and nowhere else. Committing it at enqueue
         * would leave the SDK believing it had registered after a request that never reached the
         * server, and every later change would then be compared against a fingerprint the backend
         * never saw.
         */
        fun applyConfirmed(
            store: ArselStore,
            req: QueuedRequest,
            body: String?,
            log: ArselLog,
        ) {
            req.commitHash?.let { store.lastRegisteredHash = it }
            if (req.dedupeKey == ArselStore.DEDUPE_UNSUBSCRIBE) store.subscriptionStatus = ArselStore.STATUS_REVOKED
            // Only ever set: the binding lives on the backend, and a later anonymous
            // re-registration does not undo it. Clearing it is [ArselStore.clearIdentity]'s alone.
            // Registration is the only unauthenticated request, so AuthMode.NONE is what keys the
            // response capture. Reading every 2xx body would let an events-API ack — which also
            // carries a `status` field, spelling "accepted" — clobber the subscription status.
            if (req.authMode == AuthMode.NONE) {
                captureRegistration(store, req.path, body, log)
                val sent = runCatching { JSONObject(req.body) }.getOrNull()
                store.registeredWithoutToken = sent?.has(PushBodies.FIELD_DEVICE_TOKEN) == false
                // The weekly check names nobody, and the server keeps the person it has.
                val person = sent?.readString(PushBodies.FIELD_ANONYMOUS_ID)
                if (person != null) store.registeredPerson = person
                // The in-app messages waited for this: until now the server had the last person's.
                if (store.confirmRebind(person) && Registry.initialized) Registry.inApp.refresh(force = true)
            }
        }

        /**
         * Registration returns `deviceSecret` exactly once, and only on the call that minted it —
         * missing it strands the installation without authentication forever.
         */
        private fun captureRegistration(
            store: ArselStore,
            path: String,
            body: String?,
            log: ArselLog,
        ) {
            if (body.isNullOrBlank()) return
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return
            val wasOptedOut = store.subscriptionStatus == ArselStore.STATUS_REVOKED
            json.readString(FIELD_SUBSCRIPTION_ID)?.let { store.subscriptionId = it }
            json.readString(FIELD_STATUS)?.let { store.subscriptionStatus = it }
            json.readString(FIELD_DEVICE_SECRET)?.let {
                store.deviceSecret = it
                store.secretRefused = false
                log.d("device secret stored")
                // A secret comes with a new installation, which knows nothing of an opt-out made before.
                if (wasOptedOut && store.subscriptionStatus != ArselStore.STATUS_REVOKED) store.addRequest(optOutAgain(store, path))
            }
        }

        private fun optOutAgain(
            store: ArselStore,
            registrationPath: String,
        ) = QueuedRequest(
            id = UUID.randomUUID().toString(),
            path = "$registrationPath/unsubscribe",
            body = PushBodies.unsubscribe(store.installationId).toString(),
            dedupeKey = ArselStore.DEDUPE_UNSUBSCRIBE,
            authMode = AuthMode.DEVICE,
            createdAtMs = System.currentTimeMillis(),
            person = store.anonymousId,
        )

        /** `optString` renders a JSON null as the literal "null" on Android, so the check is required. */
        private fun JSONObject.readString(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

        private const val HTTP_NOT_FOUND = 404
        private const val RENEW_INTERVAL_MS = 60L * 60 * 1000
        private const val FIELD_DEVICE_SECRET = "deviceSecret"
        private const val FIELD_SUBSCRIPTION_ID = "subscriptionId"
        private const val FIELD_STATUS = "status"
    }
}
