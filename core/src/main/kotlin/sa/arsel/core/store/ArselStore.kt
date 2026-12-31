package sa.arsel.core.store

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import sa.arsel.core.internal.EventBodies
import sa.arsel.core.log.LogLevel
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.net.DrainPolicy
import java.util.UUID

/**
 * Durable SDK state (SharedPreferences). Holds (a) config persisted so [sa.arsel.core.net.PushSyncWorker]
 * can rebuild the API client after a cold restart, (b) the device identity, (c) the message claim set,
 * and (d) the persisted request queue. Survives process death.
 *
 * `commit()` rather than `apply()` is used for the writes whose loss is unrecoverable — the
 * installation id (the backend's natural key), the device secret (issued exactly once) and the
 * request queue. Everything else can be re-derived on the next registration.
 *
 * The store is constructed over a bare [SharedPreferences] so the JVM unit tests can drive the real
 * queue/claim logic against an in-memory fake — the alternative is Robolectric, which this SDK
 * deliberately does not depend on.
 */
internal class ArselStore(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    // --- config (persisted for the worker) ---
    var baseUrl: String?
        get() = prefs.getString(KEY_BASE_URL, null)
        set(v) = prefs.edit().putString(KEY_BASE_URL, v).apply()

    var clientKey: String?
        get() = prefs.getString(KEY_CLIENT_KEY, null)
        set(v) = prefs.edit().putString(KEY_CLIENT_KEY, v).apply()

    var networkTimeoutMs: Long
        get() = prefs.getLong(KEY_TIMEOUT, DEFAULT_TIMEOUT_MS)
        set(v) = prefs.edit().putLong(KEY_TIMEOUT, v).apply()

    /** Persisted so [sa.arsel.core.net.PushSyncWorker]'s logging honours the configured level. */
    var logLevel: LogLevel
        get() =
            prefs.getString(KEY_LOG_LEVEL, null)
                ?.let { name -> LogLevel.entries.firstOrNull { it.name == name } }
                ?: LogLevel.WARN
        set(v) = prefs.edit().putString(KEY_LOG_LEVEL, v.name).apply()

    // --- device identity ---

    /**
     * Stable across FCM token rotations and the key the backend registers against.
     *
     * Synchronized because the getter mints on first read: an unguarded read-generate-write races
     * under a burst of binder threads (FCM delivery + a host call on the main thread) and would
     * hand two different ids to two concurrent registrations.
     */
    val installationId: String
        get() =
            synchronized(installationLock) {
                prefs.getString(KEY_INSTALLATION_ID, null)
                    ?: UUID.randomUUID().toString().also {
                        prefs.edit().putString(KEY_INSTALLATION_ID, it).commit()
                    }
            }

    /**
     * Person-shaped identity for someone who has not identified themselves yet.
     *
     * Deliberately NOT [installationId]. That one names the handset and is stable for the life of
     * the install; this one names whoever is currently using it and is rotated on logout, so the
     * next user of a shared device does not inherit the previous one's event history.
     *
     * Same minting race as [installationId], guarded the same way.
     */
    val anonymousId: String
        get() =
            synchronized(anonymousLock) {
                prefs.getString(KEY_ANONYMOUS_ID, null)
                    ?: UUID.randomUUID().toString().also {
                        prefs.edit().putString(KEY_ANONYMOUS_ID, it).commit()
                    }
            }

    /** Reads without minting, unlike [installationId] and [anonymousId] — the reason it exists. */
    val hasDeviceIdentity: Boolean
        get() =
            prefs.getString(KEY_INSTALLATION_ID, null) != null ||
                prefs.getString(KEY_ANONYMOUS_ID, null) != null

    /**
     * `commit()` because an unflushed write is a duplicate install event next launch. Deliberately
     * absent from [clearAll]: a reset is not a reinstall, and a real one takes the whole file.
     */
    var installReported: Boolean
        get() = prefs.getBoolean(KEY_INSTALL_REPORTED, false)
        set(v) {
            prefs.edit().putBoolean(KEY_INSTALL_REPORTED, v).commit()
        }

    /** True from a new anonymous id until the server confirms a registration that carries it. */
    val rebindPending: Boolean
        get() = prefs.getBoolean(KEY_REBIND_PENDING, false)

    /** The anonymous id of the last registration that went through. Null when a version without the inbox sent it. */
    val registeredPerson: String?
        get() = prefs.getString(KEY_REGISTERED_PERSON, null)

    /** The inbox is kept under the anonymous id, so nothing asks for it before this is true. */
    val isPersonRegistered: Boolean
        get() = !rebindPending && registeredPerson == anonymousId

    /** The server does not have this device, or not as the person using it. */
    val needsDevice: Boolean
        get() = usableSecret == null || !isPersonRegistered

    /** The server knows this device, but no push token of it: it gave none, or push was switched off. */
    var registeredWithoutToken: Boolean
        get() = prefs.getBoolean(KEY_REGISTERED_WITHOUT_TOKEN, false)
        set(v) = prefs.edit().putBoolean(KEY_REGISTERED_WITHOUT_TOKEN, v).apply()

    /** The pending id is for the same person, and the server refused it: the registration before it still serves. */
    val oldRegistrationServes: Boolean
        get() = isRepairing && deviceNotBeforeMs > 0

    val isRepairing: Boolean
        get() = prefs.getBoolean(KEY_REPAIRING, false)

    /**
     * A registration carrying [sentAnonymousId] went through. Unless the id changed again meanwhile, the
     * stored identity has to follow it: true when this queued one, in the same write, because no event
     * waiting to be sent brings it.
     */
    fun confirmRegistration(
        sentAnonymousId: String?,
        hash: String?,
    ): Boolean =
        synchronized(queueLock) {
            synchronized(anonymousLock) {
                val edit = prefs.edit()
                if (hash != null) edit.putString(KEY_REG_HASH, hash)
                if (!sentAnonymousId.isNullOrEmpty()) edit.putString(KEY_REGISTERED_PERSON, sentAnonymousId)
                val id = anonymousId
                val identify = if (sentAnonymousId == id) identifyRequest(id) else null
                val owed = identify != null && !isPersonQueued()
                if (sentAnonymousId == id && rebindPending) {
                    edit.remove(KEY_REBIND_PENDING).remove(KEY_REPAIRING).remove(KEY_IAM_CATALOGUE)
                }
                if (identify != null) edit.putLong(KEY_IAM_NOT_BEFORE, IAM_HELD)
                if (identify != null && owed) edit.putString(KEY_QUEUE, queueWith(identify))
                edit.commit()
                owed
            }
        }

    /** Whether [req] is an event of the person logged in now. */
    fun isFromPerson(req: QueuedRequest): Boolean {
        val identify = identifyRequest(anonymousId) ?: return false
        return req.path == EVENTS_PATH && EventBodies.isSamePerson(JSONObject(req.body), JSONObject(identify.body))
    }

    fun isPersonQueued(): Boolean =
        getRequests().any { !DrainPolicy.isExpired(it.createdAtMs, System.currentTimeMillis()) && isFromPerson(it) }

    /**
     * The event that carried the identity was dropped, or the app was killed before it was queued. False
     * when the server has it, or another event brings it. Marked with a dedupe key, so the worker does
     * not ask again when this one is dropped too.
     */
    fun queueIdentityAgain(): Boolean =
        synchronized(queueLock) {
            val identify = identifyRequest(anonymousId)?.copy(dedupeKey = DEDUPE_IDENTIFY)
            if (identify == null || inAppNotBeforeMs != IAM_HELD || isPersonQueued()) return false
            addRequest(identify)
            true
        }

    /** The stored identity as an event, or null when nobody is logged in. */
    private fun identifyRequest(anonymousId: String): QueuedRequest? {
        if (externalId == null && identifiedEmail == null && identifiedPhone == null) return null
        val now = System.currentTimeMillis()
        val body =
            EventBodies.event(EventBodies.EVENT_IDENTIFY, emptyMap(), anonymousId, externalId, identifiedEmail, identifiedPhone, now)
        return QueuedRequest(UUID.randomUUID().toString(), EVENTS_PATH, body.toString(), null, AuthMode.CLIENT_KEY, now)
    }

    // --- client-asserted identity (rides every event; see Arsel.identify) ---

    var externalId: String?
        get() = prefs.getString(KEY_EXTERNAL_ID, null)
        set(v) = prefs.edit().putString(KEY_EXTERNAL_ID, v).apply()

    var identifiedEmail: String?
        get() = prefs.getString(KEY_IDENTIFIED_EMAIL, null)
        set(v) = prefs.edit().putString(KEY_IDENTIFIED_EMAIL, v).apply()

    var identifiedPhone: String?
        get() = prefs.getString(KEY_IDENTIFIED_PHONE, null)
        set(v) = prefs.edit().putString(KEY_IDENTIFIED_PHONE, v).apply()

    // --- drain pacing (see RetryPolicy, PushSyncWorker) ---

    /**
     * Wall-clock instant before which the drain must not touch the network, or `0`.
     *
     * Persisted rather than held in the worker, because WorkManager's own backoff is reset by every
     * `APPEND_OR_REPLACE` enqueue — so an app that kept calling `track()` while rate-limited retried
     * every ~10s indefinitely. This gate survives that reset.
     */
    var retryNotBeforeMs: Long
        get() = prefs.getLong(KEY_RETRY_NOT_BEFORE, 0L)
        set(v) = prefs.edit().putLong(KEY_RETRY_NOT_BEFORE, v).apply()

    /** Consecutive failed drains, which is the exponent in [RetryPolicy.backoffMs]. */
    var consecutiveDrainFailures: Int
        get() = prefs.getInt(KEY_DRAIN_FAILURES, 0)
        set(v) = prefs.edit().putInt(KEY_DRAIN_FAILURES, v).apply()

    /** When a refused registration is tried again. Apart from the queue's wait, so events never sit it out. */
    var deviceNotBeforeMs: Long
        get() = prefs.getLong(KEY_DEVICE_NOT_BEFORE, 0L)
        set(v) = prefs.edit().putLong(KEY_DEVICE_NOT_BEFORE, v).apply()

    // --- session bookkeeping (see SessionTracker) ---

    /**
     * When the app last went to the background, or `0`. `commit()` because backgrounding is exactly
     * when the process gets killed — an unflushed write is lost in the case this field exists for.
     */
    var backgroundedAtMs: Long
        get() = prefs.getLong(KEY_BACKGROUNDED_AT, 0L)
        set(v) {
            prefs.edit().putLong(KEY_BACKGROUNDED_AT, v).commit()
        }

    /** Start of the session currently open, or `0` when none is. */
    var sessionStartedAtMs: Long
        get() = prefs.getLong(KEY_SESSION_STARTED_AT, 0L)
        set(v) {
            prefs.edit().putLong(KEY_SESSION_STARTED_AT, v).commit()
        }

    // --- in-app messaging ---

    /** The whole cached catalogue as one JSON blob, mirroring how the request queue is stored. */
    var inAppCatalogue: String?
        get() = prefs.getString(KEY_IAM_CATALOGUE, null)
        set(v) {
            prefs.edit().putString(KEY_IAM_CATALOGUE, v).apply()
        }

    /** When the server last gave or confirmed [inAppCatalogue]. */
    var inAppFetchedAtMs: Long
        get() = prefs.getLong(KEY_IAM_FETCHED_AT, 0L)
        set(v) = prefs.edit().putLong(KEY_IAM_FETCHED_AT, v).apply()

    /**
     * Per-message lifetime counters, as one JSON blob.
     *
     * Deliberately NOT cleared by [clearIdentity]: it records what this DEVICE has already shown a
     * person, and a logout that reset it would let the next user be shown the same message from
     * zero.
     */
    var inAppState: String?
        get() = prefs.getString(KEY_IAM_STATE, null)
        set(v) {
            prefs.edit().putString(KEY_IAM_STATE, v).apply()
        }

    /** When in-app messages may be fetched, or [IAM_HELD] until the identity after a registration is sent. */
    val inAppNotBeforeMs: Long
        get() = prefs.getLong(KEY_IAM_NOT_BEFORE, 0L)

    /** Somebody identified with something new. One write, so their messages are fetched once the server knows. */
    fun addIdentity(
        externalId: String?,
        email: String?,
        phoneNumber: String?,
    ) {
        val new =
            listOf(KEY_EXTERNAL_ID to externalId, KEY_IDENTIFIED_EMAIL to email, KEY_IDENTIFIED_PHONE to phoneNumber)
                .filter { (key, value) -> value != null && value != prefs.getString(key, null) }
        if (new.isEmpty()) return
        val edit = prefs.edit().putLong(KEY_IAM_NOT_BEFORE, IAM_HELD)
        new.forEach { (key, value) -> edit.putString(key, value) }
        edit.commit()
    }

    /** Lets the server take in the identity first. False when nothing was held. */
    fun releaseInApp(nowMs: Long): Boolean =
        synchronized(anonymousLock) {
            if (inAppNotBeforeMs != IAM_HELD) return@synchronized false
            prefs.edit().putLong(KEY_IAM_NOT_BEFORE, nowMs + IAM_SETTLE_MS).commit()
        }

    /** `{ startedAt, counts }` — session-scoped display counts, so a cap survives process death. */
    var inAppSession: String?
        get() = prefs.getString(KEY_IAM_SESSION, null)
        set(v) {
            prefs.edit().putString(KEY_IAM_SESSION, v).apply()
        }

    /** Returned by the backend exactly once, on first registration. */
    var deviceSecret: String?
        get() = prefs.getString(KEY_DEVICE_SECRET, null)
        set(v) {
            prefs.edit()
                .apply { if (v == null) remove(KEY_DEVICE_SECRET) else putString(KEY_DEVICE_SECRET, v) }
                .remove(KEY_SECRET_REFUSED)
                .commit()
        }

    /** The server refused the secret held here. It is kept until another one is in hand. */
    val secretRefused: Boolean
        get() = prefs.getBoolean(KEY_SECRET_REFUSED, false)

    /** The secret to send with, or null while the device has to register for another one. */
    val usableSecret: String?
        get() = deviceSecret.takeUnless { secretRefused }

    /** Records how the server took [secret]. False when the device holds another one by now. */
    fun markSecret(
        secret: String,
        refused: Boolean,
    ): Boolean =
        synchronized(installationLock) {
            if (deviceSecret != secret) return@synchronized false
            if (secretRefused != refused) prefs.edit().putBoolean(KEY_SECRET_REFUSED, refused).commit()
            true
        }

    /** Whether an unchanged device may register again for a secret. True at most once an hour. */
    fun startRecovery(nowMs: Long): Boolean =
        synchronized(installationLock) {
            if (nowMs - prefs.getLong(KEY_RECOVERY_AT, 0L) in 0 until RECOVERY_INTERVAL_MS) return@synchronized false
            prefs.edit().putLong(KEY_RECOVERY_AT, nowMs).commit()
        }

    /** Whether to come back as a new installation. True at most once an hour, and starts that hour. */
    fun startRenewal(nowMs: Long): Boolean =
        synchronized(installationLock) {
            if (nowMs - prefs.getLong(KEY_RENEWED_AT, 0L) in 0 until RECOVERY_INTERVAL_MS) return@synchronized false
            // The next recovery waits for this too, or it would register with no renewal to follow.
            prefs.edit().putLong(KEY_RENEWED_AT, nowMs).putLong(KEY_RECOVERY_AT, nowMs).commit()
        }

    /** The request for a new installation, until it is answered: the server may have it already. */
    var unconfirmedRenewal: String?
        get() = prefs.getString(KEY_UNCONFIRMED_RENEWAL, null)
        set(v) {
            prefs.edit().putString(KEY_UNCONFIRMED_RENEWAL, v).commit()
        }

    /** The installation this device was before, until its push token is registered again. */
    var tokenHolder: String?
        get() = prefs.getString(KEY_TOKEN_HOLDER, null)
        set(v) = prefs.edit().putString(KEY_TOKEN_HOLDER, v).apply()

    /** The new installation, once the server has it. */
    fun adoptInstallation(
        id: String,
        secret: String?,
        hasToken: Boolean,
    ): Unit =
        synchronized(installationLock) {
            prefs.edit()
                .apply { if (!hasToken) putString(KEY_TOKEN_HOLDER, tokenHolder ?: installationId) }
                .putString(KEY_INSTALLATION_ID, id)
                .putString(KEY_DEVICE_SECRET, secret)
                .remove(KEY_SECRET_REFUSED)
                .remove(KEY_UNCONFIRMED_RENEWAL)
                .commit()
        }

    /** Backend-assigned subscription row id, echoed on every registration. Diagnostics only. */
    var subscriptionId: String?
        get() = prefs.getString(KEY_SUBSCRIPTION_ID, null)
        set(v) = prefs.edit().putString(KEY_SUBSCRIPTION_ID, v).apply()

    /** Last `status` the backend reported for this subscription (e.g. `ACTIVE` / `REVOKED`). */
    var subscriptionStatus: String?
        get() = prefs.getString(KEY_SUBSCRIPTION_STATUS, null)
        set(v) = prefs.edit().putString(KEY_SUBSCRIPTION_STATUS, v).apply()

    var pushToken: String?
        get() = prefs.getString(KEY_PUSH_TOKEN, null)
        set(v) = prefs.edit().putString(KEY_PUSH_TOKEN, v).apply()

    // --- last drain outcome (diagnostics only; never drives behaviour) ---

    /** HTTP status of the most recent backend call; `-1` when there was no status line at all. */
    var lastResponseCode: Int
        get() = prefs.getInt(KEY_LAST_RESPONSE_CODE, 0)
        set(v) = prefs.edit().putInt(KEY_LAST_RESPONSE_CODE, v).apply()

    /** Path of the most recent backend call, so a support log says *which* call failed. */
    var lastResponsePath: String?
        get() = prefs.getString(KEY_LAST_RESPONSE_PATH, null)
        set(v) = prefs.edit().putString(KEY_LAST_RESPONSE_PATH, v).apply()

    var lastResponseAtMs: Long
        get() = prefs.getLong(KEY_LAST_RESPONSE_AT, 0L)
        set(v) = prefs.edit().putLong(KEY_LAST_RESPONSE_AT, v).apply()

    /** Fingerprint of the device facts the backend has confirmed. Written only on a 2xx. */
    var lastRegisteredHash: String?
        get() = prefs.getString(KEY_REG_HASH, null)
        set(v) = prefs.edit().putString(KEY_REG_HASH, v).apply()

    /**
     * True once the POST_NOTIFICATIONS prompt has been launched for this install.
     *
     * The only thing separating NOT_DETERMINED from DENIED: the OS reports both as an ungranted
     * permission. Written with `commit()` rather than `apply()` because the prompt hands control to
     * the system UI and the process can be killed behind it — losing this would report a refusal as
     * "never asked" for the rest of the install.
     */
    var notificationPermissionRequested: Boolean
        get() = prefs.getBoolean(KEY_PERMISSION_REQUESTED, false)
        set(v) {
            prefs.edit().putBoolean(KEY_PERMISSION_REQUESTED, v).commit()
        }

    // --- message claims (persisted "id:ts:state;" list, time-expired then capped) ---

    /**
     * Atomically claims [messageId] for rendering, returning false if it is already claimed.
     *
     * Two-phase: the claim starts PENDING and is only promoted by [confirmMessage]. A PENDING claim
     * that outlives [PENDING_TTL_MS] is a render that died with its process — FCM will redeliver,
     * and refusing that redelivery would drop the notification permanently.
     *
     * `commit()` for the same reason the check exists at all: FCM redelivers across process death,
     * so an unflushed claim is a duplicate notification.
     */
    fun claimMessage(
        messageId: String,
        nowMs: Long,
    ): Boolean =
        synchronized(seenLock) {
            val live = readSeen(nowMs)
            val existing = live.firstOrNull { it.id == messageId }
            val reclaimable =
                existing == null ||
                    (existing.pending && nowMs - existing.atMs > PENDING_TTL_MS)
            if (!reclaimable) return@synchronized false
            writeSeen(live.filterNot { it.id == messageId } + SeenEntry(messageId, nowMs, pending = true))
            true
        }

    /** Promotes a claim to DONE, so it blocks redeliveries for the full [SEEN_TTL_MS]. */
    fun confirmMessage(
        messageId: String,
        nowMs: Long,
    ): Unit =
        synchronized(seenLock) {
            val live = readSeen(nowMs)
            if (live.none { it.id == messageId }) return@synchronized
            writeSeen(live.map { if (it.id == messageId) SeenEntry(it.id, nowMs, pending = false) else it })
        }

    /** Drops a claim outright, so the next redelivery renders instead of being silently swallowed. */
    fun releaseMessage(
        messageId: String,
        nowMs: Long,
    ): Unit =
        synchronized(seenLock) {
            val live = readSeen(nowMs)
            val kept = live.filterNot { it.id == messageId }
            if (kept.size == live.size) return@synchronized
            writeSeen(kept)
        }

    /** Entries older than [SEEN_TTL_MS] are dropped on read; the count cap is only a backstop. */
    private fun readSeen(nowMs: Long): List<SeenEntry> =
        prefs.getString(KEY_SEEN, null)
            ?.split(ENTRY_SEPARATOR)
            ?.mapNotNull(::decodeSeenEntry)
            ?.filter { nowMs - it.atMs < SEEN_TTL_MS }
            ?: emptyList()

    private fun writeSeen(entries: List<SeenEntry>) {
        prefs.edit().putString(KEY_SEEN, encodeSeen(entries.takeLast(MAX_SEEN))).commit()
    }

    /** Parsed right-to-left: a message id may itself contain the field separator, the suffix may not. */
    private fun decodeSeenEntry(entry: String): SeenEntry? {
        val stateSplit = entry.lastIndexOf(FIELD_SEPARATOR)
        if (stateSplit <= 0) return null
        val timeSplit = entry.lastIndexOf(FIELD_SEPARATOR, stateSplit - 1)
        if (timeSplit <= 0) return null
        val timestamp = entry.substring(timeSplit + 1, stateSplit).toLongOrNull() ?: return null
        return SeenEntry(
            id = entry.substring(0, timeSplit),
            atMs = timestamp,
            pending = entry.substring(stateSplit + 1) == STATE_PENDING,
        )
    }

    private fun encodeSeen(entries: List<SeenEntry>): String =
        entries.joinToString(ENTRY_SEPARATOR.toString()) {
            val state = if (it.pending) STATE_PENDING else STATE_DONE
            "${it.id}$FIELD_SEPARATOR${it.atMs}$FIELD_SEPARATOR$state"
        }

    private class SeenEntry(val id: String, val atMs: Long, val pending: Boolean)

    // --- request queue (authority; read-modify-write under lock) ---

    fun addRequest(req: QueuedRequest) {
        synchronized(queueLock) {
            prefs.edit().putString(KEY_QUEUE, queueWith(req)).commit()
        }
    }

    private fun queueWith(req: QueuedRequest): String {
        val existing = QueuedRequest.listFromJson(prefs.getString(KEY_QUEUE, null))
        val deduped =
            req.dedupeKey
                ?.let { key -> existing.filterNot { it.dedupeKey == key && it.person == req.person } }
                ?: existing
        val droppable = deduped.filterNot { it.mustArrive }
        val trimmed = deduped - droppable.take((deduped.size - MAX_QUEUE + 1).coerceAtLeast(0)).toSet()
        // Ahead of the events of the person it is for, so that they bring the identity after it.
        val behind = if (req.authMode == AuthMode.NONE) trimmed.indexOfFirst(::isFromPerson) else -1
        val at = if (behind < 0) trimmed.size else behind
        return QueuedRequest.listToJson(trimmed.take(at) + req + trimmed.drop(at))
    }

    fun getRequests(): List<QueuedRequest> =
        synchronized(queueLock) {
            QueuedRequest.listFromJson(prefs.getString(KEY_QUEUE, null))
        }

    /**
     * Events still undelivered. Reported separately from the total because the two fail
     * independently: push can be perfectly healthy while every event is bouncing off a bad client
     * key, and a single combined number hides exactly that.
     */
    fun eventQueueDepth(): Int = getRequests().count { it.path == EVENTS_PATH }

    /**
     * Deletion by id, never a whole-list replace. A drain that wrote back "what remains" would
     * silently discard anything enqueued while it was on the network — deletion commutes with
     * append, replacement does not.
     */
    fun removeRequests(ids: Set<String>) {
        if (ids.isEmpty()) return
        synchronized(queueLock) {
            val existing = QueuedRequest.listFromJson(prefs.getString(KEY_QUEUE, null))
            val kept = existing.filterNot { ids.contains(it.id) }
            if (kept.size == existing.size) return
            prefs.edit().putString(KEY_QUEUE, QueuedRequest.listToJson(kept)).commit()
        }
    }

    // --- lifecycle ---

    /**
     * Logout: forget who the device belonged to, keep the installation and its secret.
     *
     * Rotates the anonymous id in the same breath. Keeping it would attach the next user of this
     * handset to the previous user's events — the whole reason this identity is person-shaped and
     * not the installation id. When somebody else logs in, they are stored in the same write.
     */
    fun clearIdentity(
        nextExternalId: String? = null,
        nextEmail: String? = null,
        nextPhone: String? = null,
    ): Unit =
        synchronized(anonymousLock) {
            prefs.edit()
                .putString(KEY_EXTERNAL_ID, nextExternalId)
                .putString(KEY_IDENTIFIED_EMAIL, nextEmail)
                .putString(KEY_IDENTIFIED_PHONE, nextPhone)
                .remove(KEY_SESSION_STARTED_AT)
                .rotateAnonymousId(UUID.randomUUID().toString())
                .commit()
        }

    /**
     * Once per installation, over state an earlier version wrote: somebody logged in gets a new anonymous
     * id. What they have identified with and which messages they have seen stay.
     *
     * One write for all of it, the event with the new anonymous id included, so a crash neither repeats
     * nor skips it. False when nobody was logged in, or it was done before.
     */
    fun repairIdentity(): Boolean =
        synchronized(queueLock) {
            synchronized(anonymousLock) {
                if (prefs.getBoolean(KEY_IDENTITY_REPAIRED, false)) return false
                val edit = prefs.edit().putBoolean(KEY_IDENTITY_REPAIRED, true)
                val loggedIn = externalId != null
                if (loggedIn) {
                    val id = UUID.randomUUID().toString()
                    edit.rotateAnonymousId(id).putBoolean(KEY_REPAIRING, true)
                    identifyRequest(id)?.let { edit.putString(KEY_QUEUE, queueWith(it)) }
                }
                edit.commit()
                loggedIn
            }
        }

    /** In one write, so a crash cannot leave the new id without the registration it needs. */
    private fun SharedPreferences.Editor.rotateAnonymousId(id: String): SharedPreferences.Editor =
        putString(KEY_ANONYMOUS_ID, id)
            .putBoolean(KEY_REBIND_PENDING, true)
            .remove(KEY_REG_HASH)
            .remove(KEY_DEVICE_NOT_BEFORE)
            .remove(KEY_REPAIRING)
            .remove(KEY_IAM_NOT_BEFORE)
            .remove(KEY_IAM_CATALOGUE)

    /** Full reset. Drops the installation identity and the queue; keeps the persisted config. */
    fun clearAll() {
        synchronized(queueLock) {
            synchronized(installationLock) {
                prefs.edit()
                    .remove(KEY_INSTALLATION_ID)
                    .remove(KEY_ANONYMOUS_ID)
                    .remove(KEY_REBIND_PENDING)
                    .remove(KEY_REGISTERED_PERSON)
                    .remove(KEY_REGISTERED_WITHOUT_TOKEN)
                    .remove(KEY_REPAIRING)
                    .remove(KEY_IAM_NOT_BEFORE)
                    .remove(KEY_EXTERNAL_ID)
                    .remove(KEY_IDENTIFIED_EMAIL)
                    .remove(KEY_IDENTIFIED_PHONE)
                    .remove(KEY_BACKGROUNDED_AT)
                    .remove(KEY_SESSION_STARTED_AT)
                    .remove(KEY_RETRY_NOT_BEFORE)
                    .remove(KEY_DRAIN_FAILURES)
                    .remove(KEY_IAM_CATALOGUE)
                    .remove(KEY_IAM_FETCHED_AT)
                    .remove(KEY_IAM_STATE)
                    .remove(KEY_IAM_SESSION)
                    .remove(KEY_DEVICE_SECRET)
                    .remove(KEY_SECRET_REFUSED)
                    .remove(KEY_RECOVERY_AT)
                    .remove(KEY_RENEWED_AT)
                    .remove(KEY_UNCONFIRMED_RENEWAL)
                    .remove(KEY_TOKEN_HOLDER)
                    .remove(KEY_DEVICE_NOT_BEFORE)
                    .remove(KEY_SUBSCRIPTION_ID)
                    .remove(KEY_SUBSCRIPTION_STATUS)
                    .remove(KEY_PUSH_TOKEN)
                    .remove(KEY_REG_HASH)
                    .remove(KEY_QUEUE)
                    .remove(KEY_SEEN)
                    .remove(KEY_LAST_RESPONSE_CODE)
                    .remove(KEY_LAST_RESPONSE_PATH)
                    .remove(KEY_LAST_RESPONSE_AT)
                    .commit()
            }
        }
    }

    internal companion object {
        /**
         * Shared by every instance: the app and [sa.arsel.core.net.PushSyncWorker] each build a store
         * over the same file, and with a lock each, one writes back a queue the other just added to.
         */
        private val queueLock = Any()
        private val seenLock = Any()
        private val installationLock = Any()
        private val anonymousLock = Any()

        /**
         * Also the file name (`arsel_push.xml`) excluded by `xml/arsel_push_backup_rules.xml` —
         * changing it here without changing them there silently starts backing the device secret up.
         */
        const val PREFS_NAME = "arsel_push"

        /** The public ingest route. Org-free — the client key in the header carries the tenant. */
        const val EVENTS_PATH = "/v1/events/send"

        const val DEDUPE_IDENTIFY = "identify"

        /** What the backend calls a device that will not be sent to. */
        const val STATUS_REVOKED = "REVOKED"

        const val KEY_BASE_URL = "base_url"
        const val KEY_CLIENT_KEY = "client_key"
        const val KEY_TIMEOUT = "timeout_ms"
        const val KEY_LOG_LEVEL = "log_level"
        const val KEY_INSTALLATION_ID = "installation_id"
        const val KEY_ANONYMOUS_ID = "anonymous_id"
        const val KEY_REBIND_PENDING = "rebind_pending"
        const val KEY_REGISTERED_PERSON = "registered_person"
        const val KEY_REGISTERED_WITHOUT_TOKEN = "registered_without_token"
        const val KEY_REPAIRING = "repairing"
        const val KEY_IDENTITY_REPAIRED = "identity_repaired"
        const val KEY_EXTERNAL_ID = "external_id"
        const val KEY_IDENTIFIED_EMAIL = "identified_email"
        const val KEY_IDENTIFIED_PHONE = "identified_phone"
        const val KEY_BACKGROUNDED_AT = "backgrounded_at"
        const val KEY_SESSION_STARTED_AT = "session_started_at"
        const val KEY_RETRY_NOT_BEFORE = "retry_not_before"
        const val KEY_DRAIN_FAILURES = "drain_failures"
        const val KEY_IAM_CATALOGUE = "iam_catalogue"
        const val KEY_IAM_FETCHED_AT = "iam_fetched_at"
        const val KEY_IAM_STATE = "iam_state"
        const val KEY_IAM_NOT_BEFORE = "iam_not_before"
        const val KEY_IAM_SESSION = "iam_session"
        const val KEY_DEVICE_SECRET = "device_secret"
        const val KEY_SECRET_REFUSED = "secret_refused"
        const val KEY_RECOVERY_AT = "recovery_at"
        const val KEY_RENEWED_AT = "renewed_at"
        const val KEY_UNCONFIRMED_RENEWAL = "unconfirmed_renewal"
        const val KEY_TOKEN_HOLDER = "token_holder"
        const val KEY_DEVICE_NOT_BEFORE = "device_not_before"
        const val KEY_SUBSCRIPTION_ID = "subscription_id"
        const val KEY_SUBSCRIPTION_STATUS = "subscription_status"
        const val KEY_PUSH_TOKEN = "push_token"
        const val KEY_LAST_RESPONSE_CODE = "last_response_code"
        const val KEY_LAST_RESPONSE_PATH = "last_response_path"
        const val KEY_LAST_RESPONSE_AT = "last_response_at"
        const val KEY_REG_HASH = "reg_hash"
        const val KEY_PERMISSION_REQUESTED = "permission_requested"
        const val KEY_INSTALL_REPORTED = "install_reported"
        const val KEY_QUEUE = "request_queue"
        const val KEY_SEEN = "seen_messages"
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val IAM_HELD = Long.MAX_VALUE
        const val IAM_SETTLE_MS = 5_000L
        const val RECOVERY_INTERVAL_MS = 60L * 60 * 1000
        const val MAX_QUEUE = 200
        const val MAX_SEEN = 200

        /** Must exceed FCM's retry horizon, or a redelivery lands after we forgot the message. */
        const val SEEN_TTL_MS = 24L * 60 * 60 * 1000

        /**
         * Generous against the ~20s Android allows inside `onMessageReceived`, tight enough that a
         * killed render is retried on the next redelivery rather than an hour later.
         */
        const val PENDING_TTL_MS = 60L * 1000
        const val ENTRY_SEPARATOR = ';'
        const val FIELD_SEPARATOR = ':'
        const val STATE_PENDING = "p"
        const val STATE_DONE = "d"
    }
}
