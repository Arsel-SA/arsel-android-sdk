package sa.arsel.core.inbox

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** One thing the user did to a card. Kept after it was sent, until a list that knows of it is here. */
internal class InboxAction(
    val id: String,
    val cardId: String,
    val type: String,
    val atMs: Long,
    val buttonId: String?,
    val sent: Boolean,
) {
    fun asSent() = InboxAction(id, cardId, type, atMs, buttonId, sent = true)

    fun toJson(): JSONObject =
        JSONObject().put("id", id).put("card", cardId).put("type", type).put("at", atMs).put("button", buttonId).put("sent", sent)

    companion object {
        fun fromJson(o: JSONObject) =
            InboxAction(
                o.getString("id"),
                o.getString("card"),
                o.getString("type"),
                o.getLong("at"),
                o.text("button"),
                o.optBoolean("sent"),
            )
    }
}

/** What only a new list changes. Copies of the state share it, or every mark would read and write all cards again. */
internal class InboxPage(private val messages: JSONArray) {
    fun load() {
        json
        cards
        done
    }

    val json: String by lazy { messages.toString() }

    val cards: List<ArselInboxCard> by lazy {
        (0 until messages.length()).mapNotNull { runCatching { InboxState.parseCard(messages.optJSONObject(it)) }.getOrNull() }
    }

    /** "card type" for what the server knows already. */
    val done: Set<Pair<String, String>> by lazy {
        (0 until messages.length()).mapNotNull(messages::optJSONObject).flatMap { card ->
            val id = card.text("id") ?: return@flatMap emptyList()
            val types = listOf(InboxState.VIEWED, InboxState.READ, InboxState.CLICKED)
            // A click says that it was read, and that it was viewed.
            types.take(types.indexOfLast { card.text("${it}At") != null } + 1).map { id to it }
        }.toSet()
    }
}

/** The last list from the server, what was done to it here, and whose it is. Immutable. */
internal data class InboxState(
    /** The anonymous id: the server ties an inbox to the phone and this, never to the external id. */
    val owner: String,
    val version: String? = null,
    /** As the server sent it, so an update of the SDK can read what this version ignores. */
    val page: InboxPage = InboxPage(JSONArray()),
    val actions: List<InboxAction> = emptyList(),
    val fetchedAtMs: Long? = null,
    val ttlMs: Long = 0,
    /** Server time minus this phone's. Only for hiding expired cards: the server corrects the times it is sent. */
    val skewMs: Long = 0,
    val failures: Int = 0,
    /** How many of the last failures in a row were a 429. */
    val throttled: Int = 0,
    val waitMs: Long = 0,
    val waitFromMs: Long = 0,
    /** Nothing answered. Such a wait ends as soon as there may be a network again. */
    val isUnanswered: Boolean = false,
    /** A list was asked for and did not come, so the one here counts as old whatever its age. */
    val isListWanted: Boolean = false,
) {
    private val cards get() = page.cards

    val unsent: List<InboxAction> get() = actions.filter { !it.sent }

    /** Measured from its start, so a clock that is put right meanwhile cannot make a wait endless. */
    fun isWaiting(nowMs: Long): Boolean = nowMs - waitFromMs in 0 until waitMs

    /** Only a full answer brings the server's time, so a card this phone's clock hides is worth one. */
    fun hasExpired(nowMs: Long): Boolean = cards.any { it.expiresAtMs != null && it.expiresAtMs <= nowMs + skewMs }

    fun view(nowMs: Long): ArselInboxSnapshot {
        val done = actions.map { it.cardId to it.type }.toSet()
        val list =
            cards.filter { (it.id to DELETED) !in done && (it.expiresAtMs == null || it.expiresAtMs > nowMs + skewMs) }.map {
                val clicked = it.isClicked || (it.id to CLICKED) in done
                val read = it.isRead || clicked || (it.id to READ) in done
                if (read == it.isRead && clicked == it.isClicked) it else it.with(read, clicked)
            }
        return ArselInboxSnapshot(list, list.count { !it.isRead }, fetchedAtMs)
    }

    /** The same object when there is nothing to do: an unknown card, or it was done already. */
    fun act(
        cardId: String,
        type: String,
        nowMs: Long,
        buttonId: String?,
    ): InboxState =
        if (cards.none { it.id == cardId } || (cardId to type) in page.done || actions.any { it.cardId == cardId && it.type == type }) {
            this
        } else {
            copy(actions = actions + InboxAction(UUID.randomUUID().toString(), cardId, type, nowMs, buttonId, sent = false))
        }

    /** What was saved apart from the rest. A line cut short by a crash is left out. */
    fun withMarks(lines: List<String>): InboxState {
        val known = actions.map { it.id }.toSet()
        val more = lines.mapNotNull { runCatching { InboxAction.fromJson(JSONObject(it)) }.getOrNull() }.filter { it.id !in known }
        return if (more.isEmpty()) this else copy(actions = actions + more)
    }

    fun sent(ids: Set<String>) = copy(actions = actions.map { if (it.id in ids) it.asSent() else it })

    /** [known]: what the server had been told BEFORE it was asked for this list. Dropping more would flick a read card back. */
    fun withPage(
        answer: JSONObject,
        page: InboxPage,
        known: Set<String>,
        nowMs: Long,
    ) = copy(
        version = answer.text("version"),
        page = page,
        actions = actions.filter { it.id !in known },
        ttlMs = answer.optLong("ttlSeconds").takeIf { it > 0 }?.times(1_000) ?: DEFAULT_TTL_MS,
        skewMs = parseIso(answer.text("serverTime"))?.minus(nowMs) ?: skewMs,
    ).fetched(nowMs)

    fun fetched(nowMs: Long) = copy(fetchedAtMs = nowMs, isListWanted = false).answered()

    fun wantsList() = if (isListWanted) this else copy(isListWanted = true)

    fun answered() = copy(failures = 0, throttled = 0, waitMs = 0, isUnanswered = false)

    fun networkMayBeBack() = if (isUnanswered && waitMs > 0) copy(waitMs = 0) else this

    /** For the next person: nothing of this one, and the server's wait, which is about the phone. */
    fun handedTo(owner: String) =
        InboxState(
            owner,
            skewMs = skewMs,
            failures = failures,
            throttled = throttled,
            waitMs = waitMs,
            waitFromMs = waitFromMs,
            isUnanswered = isUnanswered,
        )

    fun toJson(): String =
        JSONObject()
            .put("owner", owner).put("version", version)
            .put("actions", JSONArray().also { all -> actions.forEach { all.put(it.toJson()) } })
            .put("fetchedAtMs", fetchedAtMs).put("ttlMs", ttlMs).put("skewMs", skewMs)
            .put("failures", failures).put("throttled", throttled).put("waitMs", waitMs).put("waitFromMs", waitFromMs)
            .put("unanswered", isUnanswered).put("listWanted", isListWanted)
            .toString().dropLast(1) + ""","messages":${page.json}}"""

    companion object {
        const val VIEWED = "viewed"
        const val READ = "read"
        const val CLICKED = "clicked"
        const val DELETED = "deleted"

        /** The card types this version can show. */
        const val KNOWN_TYPE = "basic"
        private const val DEFAULT_TTL_MS = 300_000L

        fun fromJson(raw: String?): InboxState? =
            runCatching {
                val o = JSONObject(raw ?: return null)
                val actions = o.optJSONArray("actions") ?: JSONArray()
                InboxState(
                    owner = o.getString("owner"),
                    version = o.text("version"),
                    page = InboxPage(o.optJSONArray("messages") ?: JSONArray()),
                    actions =
                        (0 until actions.length()).mapNotNull {
                            runCatching {
                                InboxAction.fromJson(
                                    actions.getJSONObject(it),
                                )
                            }.getOrNull()
                        },
                    fetchedAtMs = if (o.isNull("fetchedAtMs")) null else o.getLong("fetchedAtMs"),
                    ttlMs = o.optLong("ttlMs"),
                    skewMs = o.optLong("skewMs"),
                    failures = o.optInt("failures"),
                    throttled = o.optInt("throttled"),
                    waitMs = o.optLong("waitMs"),
                    waitFromMs = o.optLong("waitFromMs"),
                    isUnanswered = o.optBoolean("unanswered"),
                    isListWanted = o.optBoolean("listWanted"),
                )
            }.getOrNull()

        /** Null leaves out this card only. */
        fun parseCard(card: JSONObject?): ArselInboxCard? {
            val content = card?.optJSONObject("content") ?: return null
            val buttons = content.optJSONArray("buttons") ?: JSONArray()
            val data = card.optJSONObject("data") ?: JSONObject()
            return ArselInboxCard(
                id = card.text("id") ?: return null,
                campaignId = card.text("campaignId"),
                type = card.text("type")?.takeIf { it == KNOWN_TYPE } ?: return null,
                title = content.text("title") ?: return null,
                body = content.text("body").orEmpty(),
                imageUrl = content.text("image"),
                buttons = (0 until buttons.length()).mapNotNull { parseButton(buttons.optJSONObject(it)) },
                data = data.keys().asSequence().mapNotNull { key -> data.text(key)?.let { key to it } }.toMap(),
                category = card.text("category"),
                isPinned = card.opt("pinned") == true,
                deliveredAtMs = parseIso(card.text("deliveredAt")) ?: return null,
                expiresAtMs = parseIso(card.text("expiresAt")),
                isRead = card.text("readAt") != null || card.text("clickedAt") != null,
                isClicked = card.text("clickedAt") != null,
            )
        }

        private fun parseButton(button: JSONObject?): ArselInboxButton? {
            val action = button?.text("action")
            return ArselInboxButton(
                id = button?.text("id") ?: return null,
                label = button.text("label") ?: return null,
                action =
                    action.takeIf { it == ArselInboxButton.ACTION_DEEP_LINK || it == ArselInboxButton.ACTION_URL }
                        ?: ArselInboxButton.ACTION_NONE,
                value = button.text("value"),
            )
        }

        private fun ArselInboxCard.with(
            isRead: Boolean,
            isClicked: Boolean,
        ) = ArselInboxCard(
            id, campaignId, type, title, body, imageUrl, buttons, data, category, isPinned, deliveredAtMs, expiresAtMs, isRead, isClicked,
        )

        private fun utc(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

        /** UTC with a `Z` only: anything else is null rather than a wrong time. Fractions are dropped. */
        fun parseIso(value: String?): Long? =
            value?.takeIf { it.endsWith("Z") }?.let { runCatching { utc("yyyy-MM-dd'T'HH:mm:ss").parse(it)?.time }.getOrNull() }

        fun iso(ms: Long): String = utc("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").format(ms)
    }
}

/** Null for a missing field, a JSON null, another type and an empty text. */
internal fun JSONObject.text(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotEmpty() }
