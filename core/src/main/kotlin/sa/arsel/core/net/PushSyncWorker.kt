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
 * A registration the server answers with 404 has a wait of its own, and is no failed drain: a push token
 * is refused for as long as the organization has push switched off, and events must not wait for that.
 * The device then registers without it, for the inbox and in-app messages, and the token waits.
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
        store.queueIdentityAgain()
        val requests = store.getRequests()
        if (requests.isEmpty()) return Result.success()

        // Ids to delete, never "what remains": anything enqueued while we were on the network must
        // survive the drain (see ArselStore.removeRequests).
        val settled = mutableSetOf<String>()
        var retry = false
        var retryAfterMs: Long? = null
        // A registration is refused or waiting, and what the device sends after it keeps its place behind it.
        var registrationWaits = false
        // A request that never expires is refused for now. Events do not depend on it, everything else does.
        var onlyEvents = false
        var optOutWaited = false
        var secretMissing = false
        var secretArrived = false
        var identityQueued = false
        var identityDropped = false

        for (req in requests) {
            if (req.id in settled) continue
            if (DrainPolicy.isExpired(req.createdAtMs, startedAt) && !req.mustArrive) {
                log.w("dropping request older than ${DrainPolicy.MAX_AGE_MS}ms: ${req.path}")
                settled.add(req.id)
                if (store.isFromPerson(req) && req.dedupeKey == null) identityDropped = true
                continue
            }
            if (req.authMode == AuthMode.NONE && DrainPolicy.isGated(store.deviceNotBeforeMs, startedAt)) {
                if (store.needsDevice) registrationWaits = true
                continue
            }
            val behindIt = req.authMode == AuthMode.DEVICE && !store.oldRegistrationServes && !req.isOptOut
            if (registrationWaits && behindIt) continue
            if (onlyEvents && req.authMode != AuthMode.CLIENT_KEY) continue
            if (req.isOptOut && isAheadOfItsPerson(store, req)) {
                optOutWaited = true
                continue
            }

            val headers =
                when (req.authMode) {
                    AuthMode.NONE -> emptyMap()

                    AuthMode.DEVICE -> {
                        val secret = store.usableSecret
                        if (secret == null && isLastPersonsAnswer(store, req)) {
                            settled.add(req.id)
                            continue
                        }
                        if (secret == null) {
                            // Only a registration brings one. Every app start and foreground asks for it.
                            secretMissing = true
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

            // It may be the next person's: what is sent again after a kill would count for them.
            if (req.authMode == AuthMode.NONE) store.removeRequests(settled)
            val unanswered = if (req.authMode == AuthMode.NONE) repeatRenewal(store, http, req.path, log) else null
            var sent = req
            var response =
                unanswered
                    ?: updateTokenHolder(store, http, req)
                    ?: http.post(req.path, currentBody(store, req), headers, req.requiresDeviceAuth)
            if (unanswered == null && response.code == ApiClient.HTTP_NOT_FOUND && store.needsDevice) {
                withoutToken(req)?.let { bare ->
                    val answer = http.post(bare.path, currentBody(store, bare))
                    if (answer.result == ApiClient.Result.SUCCESS) sent = bare
                    // A server that takes none without a token leaves the first answer standing.
                    if (answer.result != ApiClient.Result.PERMANENT) response = answer
                }
            }
            recordOutcome(store, req.path, response)
            when (response.result) {
                ApiClient.Result.SUCCESS -> {
                    if (applyConfirmed(store, sent, response.body, log)) identityQueued = true
                    if (sent === req) settled.add(req.id) else waitWithRegistration(store, req)
                    // The last person's too, if it is still here: it would count for this one again.
                    if (req.isOptOut && !store.rebindPending) settled += store.getRequests().filter { it.isOptOut }.map { it.id }
                    if (store.isFromPerson(req)) releaseInApp(store)
                    if (req.authMode == AuthMode.NONE) {
                        if (store.usableSecret == null) renewInstallation(store, http, sent, log)
                        if (store.usableSecret != null) secretArrived = true
                        // One that [captureRegistration] queued.
                        if (store.getRequests().any { it.isOptOut && it !in requests }) optOutWaited = true
                        if (store.usableSecret != null && Registry.initialized) Registry.inbox.onRegistered()
                    }
                }
                ApiClient.Result.PERMANENT -> {
                    settled.add(req.id)
                    if (store.isFromPerson(req) && req.dedupeKey == null) identityDropped = true
                    // A server that takes no registration without a token is not asked at every opening.
                    if (req.authMode == AuthMode.NONE && withoutToken(req) == null) waitWithRegistration(store, req)
                }
                ApiClient.Result.REAUTH -> {
                    val dropped = isLastPersonsAnswer(store, req)
                    if (dropped) settled.add(req.id)
                    val secret = headers[ApiClient.HEADER_DEVICE_AUTH]
                    if (secret != null && ApiClient.isUnknownDevice(response)) {
                        log.w("device refused — registering again")
                        store.markSecret(secret, refused = true)
                        requestReregistration(log)
                    } else if (!dropped) {
                        retry = true
                    }
                }
                ApiClient.Result.RETRYABLE -> {
                    if (req.authMode == AuthMode.NONE && response.code == ApiClient.HTTP_NOT_FOUND) {
                        if (isOnlyForASecret(store, req)) {
                            settled.add(req.id) // the next recovery sends another
                        } else {
                            waitWithRegistration(store, req)
                            registrationWaits = store.needsDevice
                            if (store.oldRegistrationServes) Registry.refreshMessages()
                        }
                        continue
                    }
                    retry = true
                    // Parsed all along; until now nothing read it, so a 429's Retry-After was
                    // discarded and WorkManager's fixed curve was all that happened.
                    retryAfterMs = listOfNotNull(retryAfterMs, response.retryAfterMs).maxOrNull()
                    if ((unanswered != null || req.isOptOut) && response.code != ApiClient.CODE_NO_RESPONSE) {
                        onlyEvents = true
                        continue
                    }
                    // Stop the drain outright: WorkManager's backoff carries the wait, and
                    // continuing would let a later request overtake this one — the queue's
                    // oldest-first ordering guarantee, shared with the web SDK.
                    break
                }
            }
        }

        store.removeRequests(settled)
        // Also when the identity is dropped twice: in-app messages must not wait for good.
        if (identityDropped && store.queueIdentityAgain()) identityQueued = true
        if (!store.isPersonQueued()) releaseInApp(store)

        if (!retry) {
            store.consecutiveDrainFailures = 0
            store.retryNotBeforeMs = 0
            // What waited for a registration may be ahead of it.
            val released = secretMissing && secretArrived || optOutWaited && !store.rebindPending
            return if (identityQueued || released) doWork() else Result.success()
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

    private fun waitWithRegistration(
        store: ArselStore,
        registration: QueuedRequest,
    ) {
        // Somebody else uses the device by now, and their registration was not refused.
        val person = JSONObject(registration.body).optString(PushBodies.FIELD_ANONYMOUS_ID)
        if (person.isNotEmpty() && person != store.anonymousId) return
        store.deviceNotBeforeMs = System.currentTimeMillis() + RetryPolicy.backoffMs(REFUSED_ATTEMPT, null)
    }

    /**
     * The same registration for the inbox and in-app messages only. Null for anything that has no token to
     * leave out. It commits no fingerprint: the token is still to be reported.
     */
    private fun withoutToken(req: QueuedRequest): QueuedRequest? {
        if (req.authMode != AuthMode.NONE) return null
        val body = runCatching { JSONObject(req.body) }.getOrNull() ?: return null
        if (body.remove(PushBodies.FIELD_DEVICE_TOKEN) == null) return null
        return req.copy(body = body.toString(), commitHash = null)
    }

    /** The device is registered as it is, and nobody else is using it: this only asked for another secret. */
    private fun isOnlyForASecret(
        store: ArselStore,
        registration: QueuedRequest,
    ): Boolean = store.isPersonRegistered && registration.commitHash != null && registration.commitHash == store.lastRegisteredHash

    /** Sent once the new registration is in, it would be the next person's. */
    private fun isLastPersonsAnswer(
        store: ArselStore,
        req: QueuedRequest,
    ): Boolean = store.rebindPending && !store.isRepairing && req.path.endsWith("/in-app/events")

    /** Made after a logout that is not confirmed yet: sent now, it would count for the person who left. */
    private fun isAheadOfItsPerson(
        store: ArselStore,
        optOut: QueuedRequest,
    ): Boolean = store.rebindPending && !store.isRepairing && optOut.person == store.anonymousId

    private fun releaseInApp(store: ArselStore) {
        if (store.releaseInApp(System.currentTimeMillis())) Registry.refreshMessages()
    }

    /** The body as queued, naming the installation this device is now (see [renewInstallation]). */
    private fun currentBody(
        store: ArselStore,
        req: QueuedRequest,
    ): String {
        if (req.authMode == AuthMode.CLIENT_KEY) return req.body
        val body = runCatching { JSONObject(req.body) }.getOrNull() ?: return req.body
        val id = store.installationId
        if (body.optString(PushBodies.FIELD_INSTALLATION_ID, id) == id) return req.body
        return body.put(PushBodies.FIELD_INSTALLATION_ID, id).toString()
    }

    /**
     * [registration] went through and brought no secret, so it is sent once more under a new id. Always
     * after it, never instead of it: the installation it replaces has to be up to date first.
     */
    private fun renewInstallation(
        store: ArselStore,
        http: ApiClient,
        registration: QueuedRequest,
        log: ArselLog,
    ) {
        if (!store.startRenewal(System.currentTimeMillis())) return
        val id = UUID.randomUUID().toString()
        val body = JSONObject(registration.body).put(PushBodies.FIELD_INSTALLATION_ID, id)
        store.unconfirmedRenewal = body.toString()
        sendRenewal(store, http, registration.path, body.toString(), log)
    }

    /**
     * Repeats a new installation's request that was never answered, unchanged, before anything else is
     * registered. Without its token once push was switched off meanwhile. Its answer when it is refused for
     * now, which then goes for the next registration too.
     */
    private fun repeatRenewal(
        store: ArselStore,
        http: ApiClient,
        path: String,
        log: ArselLog,
    ): ApiClient.Response? {
        val body = store.unconfirmedRenewal ?: return null
        var answer = sendRenewal(store, http, path, body, log)
        val bare = JSONObject(body)
        if (answer.code == ApiClient.HTTP_NOT_FOUND && bare.remove(PushBodies.FIELD_DEVICE_TOKEN) != null) {
            answer = sendRenewal(store, http, path, bare.toString(), log)
        }
        return answer.takeIf { it.result == ApiClient.Result.RETRYABLE }
    }

    /** Registers the old installation for the current person before the push token moves. */
    private fun updateTokenHolder(
        store: ArselStore,
        http: ApiClient,
        registration: QueuedRequest,
    ): ApiClient.Response? {
        val holder = store.tokenHolder ?: return null
        val bare = withoutToken(registration) ?: return null
        val answer = http.post(bare.path, JSONObject(bare.body).put(PushBodies.FIELD_INSTALLATION_ID, holder).toString())
        return answer.takeIf { it.result == ApiClient.Result.RETRYABLE }
    }

    private fun sendRenewal(
        store: ArselStore,
        http: ApiClient,
        path: String,
        body: String,
        log: ArselLog,
    ): ApiClient.Response {
        val response = http.post(path, body)
        if (response.result == ApiClient.Result.SUCCESS) {
            // Without a secret when the server had it already. The next recovery asks for another.
            val secret = runCatching { JSONObject(response.body.orEmpty()) }.getOrNull()?.readString(FIELD_DEVICE_SECRET)
            val sent = JSONObject(body)
            val hasToken = sent.has(PushBodies.FIELD_DEVICE_TOKEN)
            store.adoptInstallation(sent.getString(PushBodies.FIELD_INSTALLATION_ID), secret, hasToken)
            captureRegistration(store, path, response.body, log)
            log.w("device secret was lost — registered as a new installation")
        } else if (response.result != ApiClient.Result.RETRYABLE) {
            store.unconfirmedRenewal = null
        }
        return response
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
     * secret is marked refused.
     */
    private fun requestReregistration(log: ArselLog) {
        if (!Registry.initialized) return
        runCatching { Registry.controller.syncDeviceState() }
            .onFailure { log.w("could not schedule re-registration", it) }
    }

    /** Static so the 2xx bookkeeping is assertable from a JVM test without a WorkManager worker. */
    internal companion object {
        /**
         * Registration bookkeeping is committed here and nowhere else. Committing it at enqueue
         * would leave the SDK believing it had registered after a request that never reached the
         * server, and every later change would then be compared against a fingerprint the backend
         * never saw.
         *
         * True when the stored identity was queued to follow a registration.
         */
        fun applyConfirmed(
            store: ArselStore,
            req: QueuedRequest,
            body: String?,
            log: ArselLog,
        ): Boolean {
            // Only ever set: the binding lives on the backend, and a later anonymous
            // re-registration does not undo it. Clearing it is [ArselStore.clearIdentity]'s alone.
            // Registration is the only unauthenticated request, so AuthMode.NONE is what keys the
            // response capture. Reading every 2xx body would let an events-API ack — which also
            // carries a `status` field, spelling "accepted" — clobber the subscription status.
            if (req.authMode != AuthMode.NONE) {
                req.commitHash?.let { store.lastRegisteredHash = it }
                if (req.isOptOut) store.subscriptionStatus = ArselStore.STATUS_REVOKED
                return false
            }
            captureRegistration(store, req.path, body, log)
            val asked = runCatching { JSONObject(req.body) }.getOrNull()
            store.registeredWithoutToken = asked?.has(PushBodies.FIELD_DEVICE_TOKEN) == false
            if (!store.registeredWithoutToken) store.tokenHolder = null
            val sent = asked?.optString(PushBodies.FIELD_ANONYMOUS_ID)
            val wasPending = store.rebindPending
            val queued = store.confirmRegistration(sent, req.commitHash)
            if (wasPending && !store.rebindPending && store.inAppNotBeforeMs == 0L) Registry.refreshMessages()
            return queued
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
            // A secret comes with a new installation, which may know nothing of an opt-out made before.
            val status = json.readString(FIELD_STATUS)
            val wasOptedOut = store.subscriptionStatus == ArselStore.STATUS_REVOKED && status != ArselStore.STATUS_REVOKED
            if (wasOptedOut && json.readString(FIELD_DEVICE_SECRET) != null) store.addRequest(optOutAgain(store, path))
            json.readString(FIELD_SUBSCRIPTION_ID)?.let { store.subscriptionId = it }
            status?.let { store.subscriptionStatus = it }
            json.readString(FIELD_DEVICE_SECRET)?.let {
                store.deviceSecret = it
                log.d("device secret stored")
            }
        }

        private fun optOutAgain(
            store: ArselStore,
            registrationPath: String,
        ) = QueuedRequest(
            id = UUID.randomUUID().toString(),
            path = "$registrationPath/unsubscribe",
            body = PushBodies.unsubscribe(store.installationId).toString(),
            dedupeKey = QueuedRequest.DEDUPE_UNSUBSCRIBE,
            authMode = AuthMode.DEVICE,
            createdAtMs = System.currentTimeMillis(),
            person = store.anonymousId,
        )

        /** `optString` renders a JSON null as the literal "null" on Android, so the check is required. */
        private fun JSONObject.readString(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

        /** Far enough up [RetryPolicy]'s curve for its longest wait. */
        private const val REFUSED_ATTEMPT = 7
        private const val FIELD_DEVICE_SECRET = "deviceSecret"
        private const val FIELD_SUBSCRIPTION_ID = "subscriptionId"
        private const val FIELD_STATUS = "status"
    }
}
