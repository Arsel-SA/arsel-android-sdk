package sa.arsel.core.inbox

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import sa.arsel.core.log.ArselLog
import sa.arsel.core.net.ApiClient
import sa.arsel.core.store.ArselStore
import java.io.File
import kotlin.random.Random

/**
 * The inbox: the saved list, what the user did to it, and the sync of both.
 *
 * One rule keeps people apart. The saved list names its owner, and one that is not the current person's
 * counts as empty, whatever order things happened in. An answer is kept only while the person it was
 * asked for is still here.
 *
 * It does not use the request queue: 200 newer events would push a read out of that, and its order would
 * hold a read behind an event the server does not take.
 */
internal class InboxEngine(
    private val inbox: ArselInbox,
    private val store: ArselStore,
    private val file: File,
    private val scope: CoroutineScope,
    private val log: ArselLog,
    private val main: (() -> Unit) -> Unit,
    /** Queues a registration when the server does not have this phone, or not as this person's. */
    private val register: () -> Unit,
    /** Has [sendUnsent] called once there is a network, whether or not the app is still open. */
    private val whenOnline: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Reason {
        /** Only when the list is old enough. */
        DUE,

        /** Something changed that the server's answer depends on. */
        CHANGED,

        /** Somebody asked for it. */
        USER,
    }

    private val lock = Any()
    private var state: InboxState? = InboxState.fromJson(runCatching { file.readText() }.getOrNull())
    private var running = false
    private var next: Reason? = null
    private var waiting = emptyList<ArselInboxRefreshCallback>()
    private var retry: Job? = null

    /** What the listeners were last told. Main thread only. */
    private var told: List<Any?>? = null

    // --- the saved list ---

    private fun current(): InboxState =
        synchronized(lock) {
            val owner = store.anonymousId
            state?.takeIf { it.owner == owner } ?: InboxState(owner)
        }

    /** False when somebody else uses the phone by now, or there was nothing to change. */
    private fun change(
        owner: String,
        fn: (InboxState) -> InboxState,
    ): Boolean {
        synchronized(lock) {
            val before = current()
            val after = if (before.owner == owner) fn(before) else before
            if (after === before) return false
            state = after
            save(after.toJson())
        }
        announce()
        return true
    }

    /** A new file, then a rename: a kill in between leaves the old list, never half of one. */
    private fun save(json: String) {
        runCatching {
            val new = File(file.path + ".new")
            new.writeText(json)
            check(new.renameTo(file)) { "rename failed" }
        }.onFailure { log.w("the inbox could not be saved", it) }
    }

    fun snapshot(): ArselInboxSnapshot = current().view(clock())

    fun tell(listener: ArselInboxListener) = main { if (listener in inbox.listeners) hand(listener, snapshot()) }

    /** Read on the main thread at the moment it is handed over, so it is never a previous person's. */
    private fun announce() =
        main {
            val now = snapshot()
            val seen = now.cards.map(::allOf) + (now.lastUpdatedAtMs != null)
            if (seen != told) {
                told = seen
                inbox.listeners.forEach { hand(it, now) }
            }
        }

    private fun allOf(card: ArselInboxCard): List<Any?> =
        with(card) {
            listOf(id, campaignId, type, title, body, imageUrl, data, category, isPinned, deliveredAtMs, expiresAtMs, isRead, isClicked) +
                buttons.map { listOf(it.id, it.label, it.action, it.value) }
        }

    private fun hand(
        listener: ArselInboxListener,
        snapshot: ArselInboxSnapshot,
    ) {
        runCatching { listener.onInboxChanged(snapshot) }.onFailure { log.e("an inbox listener threw", it) }
    }

    fun act(
        cardId: String,
        type: String,
        buttonId: String? = null,
    ) {
        if (!change(store.anonymousId) { it.act(cardId, type, clock(), buttonId) }) return
        // Before the attempt: the app may be gone by the time a dead network gives up.
        whenOnline()
        // A short wait, so scrolling past ten cards is one request.
        scope.launch {
            delay(ACTION_DELAY_MS)
            sync()
        }
    }

    /** Logout, or one person after another. The owner check already hides the list, and this removes it. */
    fun onPersonChanged() {
        val last =
            synchronized(lock) {
                retry?.cancel()
                file.delete()
                state.also { state = null }
            }
        announce()
        if (last != null && last.owner != store.anonymousId && !last.isWaiting(clock())) sendForLast(last)
    }

    /**
     * What the last person did and the server has not heard, tried once and never saved. The server knows
     * a card by its person, so one that comes after the next person registered counts for nobody.
     */
    private fun sendForLast(last: InboxState) {
        val baseUrl = store.baseUrl ?: return
        val secret = store.deviceSecret ?: return
        if (last.unsent.isEmpty() || store.secretRefused || store.registeredPerson != last.owner) return
        val http = ApiClient(baseUrl, store.networkTimeoutMs, log)
        scope.launch {
            for (batch in last.unsent.chunked(BATCH)) {
                if (http.postActions(route(), headers(secret, last.owner), batch).result != ApiClient.Result.SUCCESS) return@launch
            }
        }
    }

    fun onForeground() {
        announce() // a card may have expired meanwhile
        sync()
    }

    /** A registration went through: the server has this phone, as the person using it. */
    fun onRegistered() {
        if (current().unsent.isNotEmpty()) whenOnline()
        sync(Reason.CHANGED)
    }

    /** For the worker, which ends when this returns. True when nothing is left to send. */
    suspend fun sendUnsent(): Boolean {
        if (current().unsent.isNotEmpty()) {
            val done = CompletableDeferred<Unit>()
            sync { done.complete(Unit) }
            done.await()
        }
        return current().unsent.isEmpty()
    }

    // --- sync ---

    /** One at a time. A call that comes during a run gets one more run. */
    fun sync(
        reason: Reason = Reason.DUE,
        callback: ArselInboxRefreshCallback? = null,
    ) {
        synchronized(lock) {
            if (callback != null) waiting = waiting + callback
            next = maxOf(next ?: reason, reason)
            if (running) return
            running = true
        }
        scope.launch {
            while (true) {
                val (now, callbacks) =
                    synchronized(lock) {
                        val now = next
                        next = null
                        if (now == null) running = false
                        now to waiting.also { waiting = emptyList() }
                    }
                val ok = runCatching { run(now ?: return@launch) }.onFailure { log.w("inbox sync failed", it) }.getOrDefault(false)
                callbacks.forEach { cb -> main { runCatching { cb.onComplete(ok) }.onFailure { log.e("an inbox callback threw", it) } } }
            }
        }
    }

    /** True when the list is up to date. */
    private fun run(reason: Reason): Boolean {
        val start = current()
        val owner = start.owner
        // After one refusal for asking too often the user may try once more, and nothing else may.
        if (start.isWaiting(clock()) && (reason != Reason.USER || start.throttled > 1)) return false

        for (batch in start.unsent.chunked(BATCH)) {
            when (val stop = send(owner, batch)) {
                null -> Unit
                NOT_READY -> return false
                else -> return backOff(owner, stop)
            }
        }
        val age = start.fetchedAtMs?.let { clock() - it }
        if (reason == Reason.DUE && age != null && age in 0 until start.ttlMs) return true

        val before = current().takeIf { it.owner == owner } ?: return false
        val known = before.actions.filter { it.sent }.map { it.id }.toSet()
        val res =
            signed(owner) { http, base, headers ->
                val ifNew = before.version?.takeIf { !before.hasExpired(clock()) }?.let { mapOf("If-None-Match" to "\"$it\"") }.orEmpty()
                http.get(
                    "$base/messages?installationId=${store.installationId}&types=${InboxState.KNOWN_TYPE}",
                    headers + ifNew,
                    authenticated = true,
                )
            }
        if (res === NOT_READY) return false
        if (res.code == ApiClient.HTTP_NOT_MODIFIED) return change(owner) { it.fetched(clock()) }
        val page = json(res)
        if (res.result != ApiClient.Result.SUCCESS || page?.optJSONArray("messages") == null || isSomebodyElses(page)) {
            return backOff(
                owner,
                res,
            )
        }
        return change(owner) { it.withPage(page, known, clock()) }
    }

    /** Null when the batch is settled, else the answer that stopped it. */
    private fun send(
        owner: String,
        batch: List<InboxAction>,
    ): ApiClient.Response? {
        val res = signed(owner) { http, base, headers -> http.postActions(base, headers, batch) }
        val isRefused = res.code == HTTP_BAD_REQUEST || res.code == HTTP_TOO_LARGE
        if (isRefused && batch.size > 1) {
            // One action the server refuses must not cost the others: find it by halves.
            val (left, right) = batch.chunked((batch.size + 1) / 2)
            return send(owner, left) ?: send(owner, right)
        }
        if (!isRefused && res.result != ApiClient.Result.SUCCESS) return res
        change(owner) { it.sent(batch.map { action -> action.id }.toSet()).answered() }
        return null
    }

    /**
     * [NOT_READY] when the phone has to register first. The queue does that, as for everything else: two
     * registrations at once would get one secret between them. [onRegistered] goes on from there.
     */
    private fun signed(
        owner: String,
        call: (http: ApiClient, base: String, headers: Map<String, String>) -> ApiClient.Response,
    ): ApiClient.Response {
        val baseUrl = store.baseUrl ?: return NOT_READY
        val secret = store.deviceSecret
        if (secret == null || store.needsDevice) {
            register()
            return NOT_READY
        }
        if (store.anonymousId != owner) return NOT_READY
        val res = call(ApiClient(baseUrl, store.networkTimeoutMs, log), route(), headers(secret, owner))
        if (res.result == ApiClient.Result.SUCCESS) store.deviceAccepted()
        if (!ApiClient.isUnknownDevice(res)) return res
        log.w("the inbox does not know this device — registering again")
        store.deviceRefused()
        store.secretRefused = true
        store.lastRegisteredHash = null
        register()
        return NOT_READY
    }

    private fun route() = "/api/v1/orgs/${store.clientKey}/app-inbox"

    private fun headers(
        secret: String,
        owner: String,
    ) = mapOf(ApiClient.HEADER_DEVICE_AUTH to secret, HEADER_ANONYMOUS_ID to owner)

    private fun ApiClient.postActions(
        base: String,
        headers: Map<String, String>,
        batch: List<InboxAction>,
    ): ApiClient.Response {
        val actions = JSONArray()
        batch.forEach {
            actions.put(
                JSONObject().put("actionId", it.id).put("messageId", it.cardId).put("type", it.type)
                    .put("occurredAt", InboxState.iso(it.atMs)).put("buttonId", it.buttonId),
            )
        }
        val body =
            JSONObject().put("installationId", store.installationId).put("sentAt", InboxState.iso(clock()))
                .put("types", JSONArray().put(InboxState.KNOWN_TYPE)).put("actions", actions)
        return post("$base/actions", body.toString(), headers, authenticated = true)
    }

    /** An answer may say whose it is. A list for anybody but the person signed in here is not shown. */
    private fun isSomebodyElses(page: JSONObject): Boolean = page.text("person")?.let { it != store.externalId } == true

    private fun backOff(
        owner: String,
        res: ApiClient.Response,
    ): Boolean {
        var waitMs = 0L
        change(owner) {
            val isThrottled = res.code == HTTP_TOO_MANY_REQUESTS
            waitMs =
                when {
                    // The server's number is another one for every phone. One of our own would bring them back together.
                    isThrottled -> {
                        val asked = res.retryAfterMs ?: Random.nextLong(THROTTLED_MIN_MS, THROTTLED_MAX_MS)
                        if (it.throttled > 0) maxOf(asked, minOf(it.waitMs * 2, HOUR_MS)) else asked
                    }
                    // The server does not have the route yet.
                    res.code == HTTP_NOT_FOUND || res.code == HTTP_BAD_REQUEST -> HOUR_MS
                    else -> maxOf(minOf(FIRST_WAIT_MS shl it.failures.coerceAtMost(MAX_DOUBLINGS), HOUR_MS), res.retryAfterMs ?: 0)
                }
            it.copy(failures = it.failures + 1, throttled = if (isThrottled) it.throttled + 1 else 0, waitMs = waitMs, waitFromMs = clock())
        }
        if (waitMs in 1 until HOUR_MS) {
            synchronized(lock) {
                retry?.cancel()
                retry =
                    scope.launch {
                        delay(waitMs)
                        sync()
                    }
            }
        }
        return false
    }

    private fun json(res: ApiClient.Response): JSONObject? = runCatching { JSONObject(res.body.orEmpty()) }.getOrNull()

    private companion object {
        /** Not an answer, and not a failure either: no wait follows. */
        val NOT_READY = ApiClient.Response(ApiClient.Result.RETRYABLE, ApiClient.CODE_NO_RESPONSE, null, null)
        const val HEADER_ANONYMOUS_ID = "X-Arsel-Anonymous-ID"
        const val BATCH = 50
        const val HOUR_MS = 3_600_000L
        const val FIRST_WAIT_MS = 5_000L
        const val MAX_DOUBLINGS = 10
        const val THROTTLED_MIN_MS = 30_000L
        const val THROTTLED_MAX_MS = 300_000L
        const val ACTION_DELAY_MS = 500L
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_NOT_FOUND = 404
        const val HTTP_TOO_LARGE = 413
        const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
