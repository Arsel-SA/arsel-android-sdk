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

/** The last list from the server, what was done to it here, and whose it is. Immutable. */
internal data class InboxState(
    /** The anonymous id: the server ties an inbox to the phone and this, never to the external id. */
    val owner: String,
    val version: String? = null,
    /** As the server sent it, so an update of the SDK can read what this version ignores. */
    val messages: JSONArray = JSONArray(),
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
) {
    private val cards: List<ArselInboxCard> by lazy {
        (0 until messages.length()).mapNotNull { runCatching { parseCard(messages.optJSONObject(it)) }.getOrNull() }
    }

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
        if (cards.none { it.id == cardId } || actions.any { it.cardId == cardId && it.type == type }) {
            this
        } else {
            copy(actions = actions + InboxAction(UUID.randomUUID().toString(), cardId, type, nowMs, buttonId, sent = false))
        }

    fun sent(ids: Set<String>) = copy(actions = actions.map { if (it.id in ids) it.asSent() else it })

    /** [known]: what the server had been told BEFORE it was asked for this list. Dropping more would flick a read card back. */
    fun withPage(
        page: JSONObject,
        known: Set<String>,
        nowMs: Long,
    ) = copy(
        version = page.text("version"),
        messages = page.getJSONArray("messages"),
        actions = actions.filter { it.id !in known },
        ttlMs = page.optLong("ttlSeconds").takeIf { it > 0 }?.times(1_000) ?: DEFAULT_TTL_MS,
        skewMs = parseIso(page.text("serverTime"))?.minus(nowMs) ?: skewMs,
    ).fetched(nowMs)

    fun fetched(nowMs: Long) = copy(fetchedAtMs = nowMs).answered()

    fun answered() = copy(failures = 0, throttled = 0, waitMs = 0)

    fun toJson(): String =
        JSONObject()
            .put("owner", owner).put("version", version).put("messages", messages)
            .put("actions", JSONArray().also { all -> actions.forEach { all.put(it.toJson()) } })
            .put("fetchedAtMs", fetchedAtMs).put("ttlMs", ttlMs).put("skewMs", skewMs)
            .put("failures", failures).put("throttled", throttled).put("waitMs", waitMs).put("waitFromMs", waitFromMs)
            .toString()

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
                    messages = o.optJSONArray("messages") ?: JSONArray(),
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
                )
            }.getOrNull()

        /** Null leaves out this card only. */
        private fun parseCard(card: JSONObject?): ArselInboxCard? {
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
