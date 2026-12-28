package sa.arsel.core.inbox

/** The inbox at one moment. The list and the count always belong together. */
public class ArselInboxSnapshot internal constructor(
    /** In the order to show them. Expired and deleted cards are left out. */
    public val cards: List<ArselInboxCard>,
    public val unreadCount: Int,
    /** Null until the first list has arrived: tells "no messages" from "not loaded yet". */
    public val lastUpdatedAtMs: Long?,
)

public class ArselInboxCard internal constructor(
    /** This card in this inbox. What every call about a card takes. */
    public val id: String,
    /** The campaign it came from, the same on every device. Null when the server did not say. */
    public val campaignId: String?,
    public val type: String,
    public val title: String,
    public val body: String,
    public val imageUrl: String?,
    public val buttons: List<ArselInboxButton>,
    public val data: Map<String, String>,
    public val category: String?,
    public val isPinned: Boolean,
    public val deliveredAtMs: Long,
    public val expiresAtMs: Long?,
    public val isRead: Boolean,
    public val isClicked: Boolean,
)

public class ArselInboxButton internal constructor(
    public val id: String,
    public val label: String,
    /** One of the `ACTION_` values. An action this version does not know arrives as [ACTION_NONE]. */
    public val action: String,
    /** The link to open. Your app opens it: the SDK opens nothing by itself. */
    public val value: String?,
) {
    public companion object {
        public const val ACTION_DEEP_LINK: String = "deep_link"
        public const val ACTION_URL: String = "url"

        /** Do nothing. */
        public const val ACTION_NONE: String = "none"
    }
}

public fun interface ArselInboxListener {
    /** Main thread. */
    public fun onInboxChanged(snapshot: ArselInboxSnapshot)
}

public fun interface ArselInboxRefreshCallback {
    /** Main thread. False when the server could not be asked: the saved list is still there. */
    public fun onComplete(success: Boolean)
}
