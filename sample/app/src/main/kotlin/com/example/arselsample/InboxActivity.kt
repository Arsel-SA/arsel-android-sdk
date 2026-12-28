package com.example.arselsample

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import sa.arsel.core.Arsel
import sa.arsel.core.inbox.ArselInboxButton
import sa.arsel.core.inbox.ArselInboxCard
import sa.arsel.core.inbox.ArselInboxListener
import sa.arsel.core.inbox.ArselInboxSnapshot

/** The smallest inbox screen: the SDK holds the list, the app draws it. */
class InboxActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var list: LinearLayout

    private val listener = ArselInboxListener { show(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this)
        list = column()
        val root = column().apply {
            setPadding(PADDING, PADDING, PADDING, PADDING)
            addView(status)
            addView(button("Refresh") { refresh() })
            addView(list)
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onStart() {
        super.onStart()
        Arsel.inbox.addListener(listener)
        refresh()
    }

    override fun onStop() {
        Arsel.inbox.removeListener(listener)
        super.onStop()
    }

    private fun refresh() = Arsel.inbox.refresh { SdkEventLog.log("inbox refresh -> $it") }

    private fun show(inbox: ArselInboxSnapshot) {
        status.text = when {
            inbox.lastUpdatedAtMs == null -> "Not loaded yet"
            inbox.cards.isEmpty() -> "No messages"
            else -> "${inbox.cards.size} messages, ${inbox.unreadCount} unread"
        }
        list.removeAllViews()
        inbox.cards.forEach { list.addView(row(it)) }
    }

    private fun row(card: ArselInboxCard): View = column().apply {
        setPadding(0, PADDING, 0, 0)
        addView(
            TextView(context).apply {
                text = card.title
                setTypeface(null, if (card.isRead) Typeface.NORMAL else Typeface.BOLD)
                setOnClickListener { Arsel.inbox.markRead(card.id) }
            },
        )
        addView(TextView(context).apply { text = card.body })
        card.buttons.forEach { addView(button(it.label) { tap(card, it) }) }
        addView(button("Delete") { Arsel.inbox.delete(card.id) })
        // This screen draws every card at once. A list that scrolls calls it when the card comes into view.
        Arsel.inbox.markViewed(card.id)
    }

    private fun tap(card: ArselInboxCard, button: ArselInboxButton) {
        Arsel.inbox.markClicked(card.id, button.id)
        val link = button.value ?: return
        if (button.action == ArselInboxButton.ACTION_NONE) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        } catch (e: ActivityNotFoundException) {
            SdkEventLog.log("no app opens $link")
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    private companion object {
        const val PADDING = 48
    }
}
