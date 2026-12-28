package sa.arsel.core.inbox

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The messages saved for the person using this phone. The SDK has no screen for them: your app draws
 * the list from [snapshot].
 *
 * Every call returns at once and works offline. Before [sa.arsel.core.Arsel.initialize] the inbox is
 * empty and the calls do nothing, but a listener added then is told once there is something to show.
 */
public class ArselInbox internal constructor(
    private val main: (() -> Unit) -> Unit = { Handler(Looper.getMainLooper()).post(it) },
) {
    @Volatile
    internal var engine: InboxEngine? = null

    internal val listeners = CopyOnWriteArraySet<ArselInboxListener>()

    /** What is on this phone now. Never waits for the network. */
    public val snapshot: ArselInboxSnapshot
        get() = engine?.snapshot() ?: ArselInboxSnapshot(emptyList(), 0, null)

    /**
     * Ask the server now, for example when the inbox opens or the user pulls to refresh. The SDK also
     * asks by itself when the app comes to the foreground and after a login. The callback
     * always answers: false before `initialize()`, and while the phone still has to register.
     */
    @JvmOverloads
    public fun refresh(callback: ArselInboxRefreshCallback? = null) {
        engine?.let { return it.sync(InboxEngine.Reason.USER, callback) }
        Log.w("Arsel", "SDK not initialized, call Arsel.initialize() first")
        val answer = callback ?: return
        main { runCatching { answer.onComplete(false) }.onFailure { Log.e("Arsel", "an inbox callback threw", it) } }
    }

    /** Call it when the card is on the screen: only your app knows. */
    public fun markViewed(cardId: String): Unit = started { it.act(cardId, InboxState.VIEWED) }

    public fun markRead(cardId: String): Unit = started { it.act(cardId, InboxState.READ) }

    /** Also marks it read. Opening the link is up to your app. */
    @JvmOverloads
    public fun markClicked(
        cardId: String,
        buttonId: String? = null,
    ): Unit = started { it.act(cardId, InboxState.CLICKED, buttonId) }

    public fun delete(cardId: String): Unit = started { it.act(cardId, InboxState.DELETED) }

    /** Called on the main thread: once when added, then whenever the list or the count changes. */
    public fun addListener(listener: ArselInboxListener) {
        listeners.add(listener)
        engine?.tell(listener)
    }

    public fun removeListener(listener: ArselInboxListener) {
        listeners.remove(listener)
    }

    private fun started(block: (InboxEngine) -> Unit) {
        val engine = this.engine ?: return run { Log.w("Arsel", "SDK not initialized, call Arsel.initialize() first") }
        runCatching { block(engine) }.onFailure { Log.e("Arsel", "inbox call failed", it) }
    }
}
