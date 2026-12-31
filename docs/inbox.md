# App inbox

Messages that stay in your app until the person deletes them or they expire. The SDK keeps the list, the
unread count and what the person did. It has no ready-made screen: your app draws the list.

It needs no push token, no notification permission and no Firebase. A person who refused notifications
still gets the messages.

## Show it

```kotlin
class InboxActivity : AppCompatActivity() {
    private val listener = ArselInboxListener { inbox ->
        adapter.submitList(inbox.cards)
        badge.text = "${inbox.unreadCount}"
        empty.isVisible = inbox.cards.isEmpty() && inbox.lastUpdatedAtMs != null
    }

    override fun onStart() {
        super.onStart()
        Arsel.inbox.addListener(listener)   // called at once with what is on the phone
        Arsel.inbox.refresh()               // and again when the server had something new
    }

    override fun onStop() {
        Arsel.inbox.removeListener(listener)
        super.onStop()
    }
}
```

A listener is held until you remove it. It is called on the main thread: once when added, then whenever
the list or the count changes.

`Arsel.inbox` is never null. Before `Arsel.initialize()` it is empty and its calls do nothing. Call
`initialize` in `Application.onCreate`: that is also what lets actions made offline go out after the app
was closed.

## Say what the person did

| Call | When |
| --- | --- |
| `markViewed(cardId)` | the card was on the screen. Only your app knows |
| `markRead(cardId)` | the person opened it |
| `markClicked(cardId, buttonId)` | the person tapped it, or one of its buttons. Also marks it read |
| `delete(cardId)` | the person removed it |

All four take the card's own `id` and work offline. Calling one twice counts once. `snapshot` shows a read,
a click or a delete at once. It does not show `markViewed`, which is only reported.

The SDK opens no link. When a card or a button is tapped, call `markClicked` and open the link yourself:

```kotlin
when (button.action) {
    ArselInboxButton.ACTION_DEEP_LINK, ArselInboxButton.ACTION_URL -> open(button.value)
    else -> Unit
}
```

An action this version of the SDK does not know arrives as `ACTION_NONE`: do nothing.

## The list

- The order is the server's. Expired and deleted cards are left out, also while the phone is offline.
- `unreadCount` is counted from the same list, so the two always agree.
- `lastUpdatedAtMs` is null until the first list has arrived. Use it to tell "no messages" from "not
  loaded yet".
- `campaignId` is the same on every device, for your own analytics. It can be null.
- A card type this version does not know is left out.

## When it asks the server

When the app comes to the foreground and the list is older than the server allows, after a login, and
when you call `refresh()`. Call `refresh()` when your inbox opens or the person pulls to refresh. Its
callback says whether the server could be asked. Right after an install or a logout the phone registers
first, and after a login the list is asked for a few seconds after the server took the identity. Until then
the callback says `false`, and the list reaches your listener by itself.

When the server asks the SDK to wait, it waits, also after a restart or a logout. `refresh()` still asks
during a wait, except after a `429`: it then asks once more, and not again before the wait is over. A try
that gets no answer does not count.

## Offline

The last list stays. Actions are saved on the phone and sent when there is a connection, also when the app
was closed meanwhile.

## Who sees it

The inbox belongs to the person using this phone, known by the anonymous ID.

- The first `identify()` keeps the list.
- `reset()`, and `identify()` with another `externalId`, remove the list from memory and from the phone at
  once. The next person starts with an empty one.
- Logging out and in again also starts a new list, for the same person too.
- Actions not sent before a logout are tried once more at the logout. They are lost without a connection, and
  while the server has asked the phone to wait: they must not count for the next person.
