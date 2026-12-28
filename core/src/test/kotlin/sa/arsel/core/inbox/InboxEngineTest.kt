package sa.arsel.core.inbox

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sa.arsel.core.log.ArselLog
import sa.arsel.core.log.LogLevel
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeBackend.Answer
import sa.arsel.core.testing.FakeBackend.Companion.cardOf
import sa.arsel.core.testing.FakeBackend.Companion.inboxOf
import sa.arsel.core.testing.FakeSharedPreferences
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The inbox over real HTTP, with a clock the test moves. */
class InboxEngineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val store = ArselStore(FakeSharedPreferences())
    private val inbox = ArselInbox()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var backend: FakeBackend
    private lateinit var file: File
    private lateinit var engine: InboxEngine

    @Volatile private var now = NOW

    @Volatile private var registrationsAsked = 0

    @Volatile private var workAsked = 0

    @Before
    fun setUp() {
        backend = FakeBackend()
        file = File(folder.root, "inbox.json")
        store.baseUrl = backend.url
        store.clientKey = "pub_x"
        store.networkTimeoutMs = TIMEOUT_MS
        store.deviceSecret = "good"
        store.registeredPerson = store.anonymousId
        backend.secrets[store.installationId] = "good"
        engine = started()
    }

    @After
    fun tearDown() {
        scope.cancel()
        backend.close()
    }

    /** As after the app was killed: only the file is left. */
    private fun started() =
        InboxEngine(
            inbox, store, file, scope, ArselLog(LogLevel.NONE), { it() }, { registrationsAsked++ }, { workAsked++ }, { now },
        ).also { inbox.engine = it }

    // --- the list ---

    @Test
    fun `the list arrives in the server's order with what the card says`() {
        val content = ""","image":"https://x/i.png","buttons":[{"id":"b1","label":"Open","action":"url","value":"https://x"}]"""
        answer(
            cardOf("2", ""","campaignId":"c2","pinned":true,"category":"offers","data":{"k":"v","n":1}""", content),
            cardOf("1", ""","readAt":"2026-12-01T11:00:00.000Z""""),
        )
        assertTrue(refresh())

        val (first, second) = inbox.snapshot.cards
        assertEquals(listOf("2", "c2", "offers", "https://x/i.png"), listOf(first.id, first.campaignId, first.category, first.imageUrl))
        assertTrue(first.isPinned)
        assertEquals(mapOf("k" to "v"), first.data)
        assertEquals(listOf("b1", "Open", "url", "https://x"), first.buttons.single().let { listOf(it.id, it.label, it.action, it.value) })
        assertNull("optional", second.campaignId)
        assertTrue(second.isRead)
        assertEquals(1, inbox.snapshot.unreadCount)
        assertEquals(NOW, inbox.snapshot.lastUpdatedAtMs)
        assertEquals(store.anonymousId, backend.calls.single().anonymousId)
    }

    @Test
    fun `what this version does not know is left out and nothing crashes`() {
        answer(
            """{"id":"new","type":"carousel","content":{"title":"t"},"deliveredAt":"2026-12-01T10:00:00Z"}""",
            "null",
            "7",
            """{"id":5,"type":"basic"}""",
            """{"id":"no-title","type":"basic","content":{},"deliveredAt":"2026-12-01T10:00:00Z"}""",
            cardOf(
                "1",
                ""","glow":{"a":[1]},"data":7,"pinned":"yes"""",
                ""","buttons":[{"id":"b","label":"L","action":"confetti"},null,3]""",
            ),
        )
        assertTrue(refresh())

        val card = inbox.snapshot.cards.single()
        assertEquals("1", card.id)
        assertEquals(ArselInboxButton.ACTION_NONE, card.buttons.single().action)
        assertFalse(card.isPinned)
    }

    @Test
    fun `an answer that is no list keeps the last one`() {
        answer(cardOf("1"))
        refresh()
        listOf("""{"messages":{}}""", "<html>", "").forEach {
            now += HOUR
            backend.inbox = { _ -> Answer(200, it) }
            assertFalse(refresh())
        }
        assertEquals(listOf("1"), shown())
    }

    @Test
    fun `an expired card goes by itself, by the server's clock`() {
        // This phone is a day behind.
        val card = cardOf("1", ""","expiresAt":"${InboxState.iso(NOW + DAY + 1_000)}"""")
        val serverTime = ""","serverTime":"${InboxState.iso(NOW + DAY)}""""
        backend.inbox = { Answer(200, inboxOf(card, more = serverTime)) }
        refresh()
        assertEquals(listOf("1"), shown())
        now += 2_000
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    fun `a list that did not change is not sent again`() {
        answer(cardOf("1"))
        refresh()
        backend.inbox = { Answer(304, "") }
        now += HOUR
        assertTrue(refresh())
        assertEquals("\"v1\"", backend.calls.last().ifNoneMatch)
        assertEquals(listOf("1"), shown())
        assertEquals(now, inbox.snapshot.lastUpdatedAtMs)
    }

    @Test
    fun `a card hidden by a wrong clock comes back once the server says the time`() {
        var serverNow = NOW + DAY
        val card = cardOf("1", ""","expiresAt":"${InboxState.iso(NOW + DAY + HOUR)}"""")
        backend.inbox = {
            if (it.ifNoneMatch == "\"v1\"") {
                Answer(304, "")
            } else {
                Answer(200, inboxOf(card, more = ""","serverTime":"${InboxState.iso(serverNow)}""""))
            }
        }
        refresh() // the phone is a day behind
        assertEquals(listOf("1"), shown())

        now += DAY + 60_000 // put right
        serverNow += 60_000
        assertEquals(emptyList<String>(), shown())
        assertTrue(sync(InboxEngine.Reason.DUE))
        assertEquals(listOf("1"), shown())
    }

    // --- whose list it is ---

    @Test
    fun `an answer for somebody else is dropped`() {
        store.externalId = "A"
        listOf(""","person":"A"""", ""","person":null""", "").forEach {
            backend.inbox = { _ -> Answer(200, inboxOf(cardOf("1"), more = it)) }
            assertTrue(it, refresh())
        }
        backend.inbox = { Answer(200, inboxOf(cardOf("2"), more = ""","person":"B"""")) }
        assertFalse(refresh())
        assertEquals(listOf("1"), shown())
    }

    @Test
    fun `logout clears the list and the file at once and a late answer brings nothing back`() {
        answer(cardOf("1"))
        refresh()
        val onTheWire = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        backend.inbox = {
            onTheWire.countDown()
            letGo.await(WAIT_S, TimeUnit.SECONDS)
            Answer(200, inboxOf(cardOf("late"), version = "v2"))
        }
        val done = refreshLater()
        assertTrue(onTheWire.await(WAIT_S, TimeUnit.SECONDS))
        engine.act("1", InboxState.READ)

        logout()
        assertEquals(emptyList<String>(), shown())
        assertFalse(file.exists())
        letGo.countDown()
        assertTrue(done.await(WAIT_S, TimeUnit.SECONDS))

        assertEquals(emptyList<String>(), shown())
        assertFalse(file.exists())
        registered()
        answer()
        refresh()
        assertEquals(store.anonymousId, backend.calls.last().anonymousId)
    }

    @Test
    fun `what the last person did is still sent at logout, as theirs`() {
        answer(cardOf("1"))
        refresh()
        val lastPerson = store.anonymousId
        inbox.markRead("1")
        logout()

        waitFor { backend.attempts("actions") == 1 }
        val call = backend.calls.last { it.path.endsWith("/actions") }
        assertEquals(lastPerson, call.anonymousId)
        assertEquals("1", call.body.getJSONArray("actions").getJSONObject(0).getString("messageId"))
        assertFalse(file.exists())
        assertEquals(emptyList<String>(), shown())
    }

    /** The file is written on another thread than the logout: whatever is left there names its owner. */
    @Test
    fun `a file of another person counts as empty`() {
        answer(cardOf("1"))
        refresh()
        val old = file.readText()
        logout()
        file.writeText(old)

        engine = started()

        assertEquals(emptyList<String>(), shown())
        assertNull(inbox.snapshot.lastUpdatedAtMs)
    }

    @Test
    fun `nothing is asked until the server has heard of the logout`() {
        logout()
        assertFalse(refresh())
        assertEquals(0, backend.calls.size)
        assertEquals(1, registrationsAsked)

        registered()
        answer(cardOf("for-b"))
        engine.onRegistered()
        waitFor { shown() == listOf("for-b") }
    }

    // --- actions ---

    @Test
    fun `an action shows at once, goes out once and stays when the list is older`() {
        answer(cardOf("1"), cardOf("2"), cardOf("3"))
        refresh()
        inbox.markViewed("1")
        inbox.markRead("1")
        inbox.markRead("1")
        inbox.markClicked("2", "b1")
        inbox.delete("3")
        inbox.markRead("unknown")

        assertEquals(listOf("1", "2"), shown())
        assertEquals(0, inbox.snapshot.unreadCount)
        assertTrue(inbox.snapshot.cards[1].isClicked)
        waitFor { backend.attempts("actions") == 1 && unsent() == 0 }
        val sent = backend.calls.last { it.path.endsWith("/actions") }.body
        val types = sent.getJSONArray("actions").let { all -> (0 until all.length()).map { all.getJSONObject(it) } }
        assertEquals(listOf("1 viewed", "1 read", "2 clicked", "3 deleted"), types.map { "${it["messageId"]} ${it["type"]}" })
        assertEquals("b1", types[2].getString("buttonId"))
        assertEquals(InboxState.iso(NOW), sent.getString("sentAt"))
    }

    @Test
    fun `a card read while the list was on its way does not turn unread again`() {
        answer(cardOf("1"))
        refresh()
        backend.inbox = {
            engine.act("1", InboxState.READ)
            Answer(200, inboxOf(cardOf("1"), version = "v2"))
        }
        refresh()
        assertEquals(0, inbox.snapshot.unreadCount)
    }

    @Test
    fun `offline the list stays and the actions go out later without the app`() {
        answer(cardOf("1"), cardOf("2"))
        refresh()
        val url = store.baseUrl
        store.baseUrl = "http://127.0.0.1:1"
        inbox.markRead("1")
        inbox.delete("2")
        assertEquals("asked for before the attempt, once for both", 1, workAsked)
        assertFalse(onNetwork())

        engine = started() // the app was killed
        assertEquals(listOf("1"), shown())
        assertEquals(0, inbox.snapshot.unreadCount)
        assertEquals(2, unsent())

        store.baseUrl = url
        now += HOUR
        assertTrue(onNetwork())
        assertEquals(0, unsent())
        assertEquals(2, backend.calls.last { it.path.endsWith("/actions") }.body.getJSONArray("actions").length())
    }

    @Test
    fun `a mark is on disk when the call returns, without writing the list again`() {
        answer(cardOf("1"), cardOf("2"))
        refresh()
        val list = file.readText()
        store.baseUrl = "http://127.0.0.1:1"
        inbox.markRead("1")
        assertEquals(list, file.readText())
        File(file.path + ".marks").appendText("{\"id\":\"cut sh")

        engine = started() // killed right after
        assertEquals(1, inbox.snapshot.unreadCount)
        inbox.markRead("2")
        engine = started()
        assertEquals(0, inbox.snapshot.unreadCount)
        logout()
        assertEquals(emptyList<String>(), folder.root.list()!!.toList())
    }

    @Test
    fun `a mark the server already has is not sent again`() {
        val at = "\"2026-12-01T11:00:00.000Z\""
        answer(
            cardOf("seen", ""","viewedAt":$at"""),
            cardOf("read", ""","viewedAt":$at,"readAt":$at"""),
            cardOf("tapped", ""","clickedAt":$at"""),
        )
        refresh()
        listOf("seen", "read", "tapped").forEach(inbox::markViewed)
        listOf("read", "tapped").forEach(inbox::markRead)
        inbox.markClicked("tapped")
        assertEquals(0, workAsked)

        inbox.markRead("seen")
        assertEquals(1, workAsked)
    }

    @Test
    fun `one action the server refuses does not hold up the others`() {
        answer(*(1..60).map { cardOf("$it") }.toTypedArray())
        refresh()
        val taken = mutableSetOf<String>()
        backend.actions = { call ->
            val ids =
                call.body.getJSONArray("actions").let {
                        all ->
                    (0 until all.length()).map { all.getJSONObject(it).getString("messageId") }
                }
            if ("7" in ids || ids.size > MOST_ACTIONS) Answer(400, "{}") else Answer(200, "{}").also { taken += ids }
        }
        repeat(60) { inbox.markRead("${it + 1}") }
        assertTrue(onNetwork())
        assertEquals((1..60).map { "$it" }.toSet() - "7", taken)
    }

    // --- waiting ---

    @Test
    fun `the server's wait counts, and only the user may try once more`() {
        answer(cardOf("1"))
        refresh()
        backend.inbox = { Answer(429, "{}", retryAfterSeconds = 60) }
        now += HOUR
        assertFalse(refresh())
        val calls = backend.calls.size

        sync(InboxEngine.Reason.DUE)
        sync(InboxEngine.Reason.CHANGED)
        assertEquals(calls, backend.calls.size)
        refresh()
        assertEquals("the user may", calls + 1, backend.calls.size)
        refresh()
        assertEquals("once", calls + 1, backend.calls.size)

        now += 119_000
        refresh()
        assertEquals("twice the wait after the second refusal", calls + 1, backend.calls.size)
        now += 2_000
        answer(cardOf("2"))
        assertTrue(sync(InboxEngine.Reason.DUE))
        assertEquals(listOf("2"), shown())
    }

    @Test
    fun `a wait survives the app and a clock that was put right`() {
        backend.inbox = { Answer(503, "{}", retryAfterSeconds = 600) }
        refresh()
        engine = started()
        sync(InboxEngine.Reason.DUE)
        assertEquals(1, backend.calls.size)

        now -= DAY
        sync(InboxEngine.Reason.DUE)
        assertEquals(2, backend.calls.size)
    }

    @Test
    fun `without the feature the phone waits as long as the server says and refresh may ask`() {
        backend.inbox = { Answer(200, inboxOf(ttlSeconds = 3_600, version = "off")) }
        assertTrue(refresh())
        now += HOUR - 1_000
        sync(InboxEngine.Reason.DUE)
        assertEquals(1, backend.calls.size)

        answer(cardOf("1"))
        refresh()
        assertEquals("switched on meanwhile", listOf("1"), shown())
        backend.inbox = { Answer(200, inboxOf(ttlSeconds = 3_600, version = "off")) }
        now += HOUR
        sync(InboxEngine.Reason.DUE)
        now += HOUR + 1_000
        answer(cardOf("2"))
        sync(InboxEngine.Reason.DUE)
        assertEquals("asked again by itself", listOf("2"), shown())
    }

    // --- the device ---

    @Test
    fun `a device the server lost registers again and goes on`() {
        answer(cardOf("1"))
        backend.secrets.clear()
        assertFalse(refresh())
        assertTrue(store.secretRefused)
        assertEquals(1, registrationsAsked)

        refresh()
        assertEquals("not asked with a refused secret", 1, backend.calls.size)
        backend.secrets[store.installationId] = "good"
        store.secretRefused = false
        engine.onRegistered()
        waitFor { shown() == listOf("1") }
    }

    @Test
    fun `a phone that has not registered asks for that first`() {
        store.deviceSecret = null
        assertFalse(refresh())
        assertEquals(1, registrationsAsked)
        assertEquals(0, backend.calls.size)
    }

    // --- listeners ---

    @Test
    fun `a listener is told once when added and then only of changes`() {
        val told = mutableListOf<String>()
        val listener = ArselInboxListener { told += "${it.cards.size} ${it.unreadCount}" }
        inbox.addListener { error("the app's own fault") }
        inbox.addListener(listener)
        answer(cardOf("1"))
        refresh()
        now += HOUR
        refresh()
        inbox.markViewed("1")
        inbox.markRead("1")
        logout()
        assertEquals(listOf("0 0", "1 1", "1 0", "0 0"), told)

        inbox.removeListener(listener)
        registered()
        refresh()
        assertEquals(4, told.size)
    }

    @Test
    fun `a listener hears of every change of a card and not of a mere refresh`() {
        var told = 0
        inbox.addListener { told++ }
        val button = { value: String -> ""","buttons":[{"id":"b","label":"L","action":"url","value":"$value"}]""" }
        val versions =
            listOf(
                cardOf("1"),
                cardOf("1", content = ""","image":"https://x/1.png""""),
                cardOf("1", content = button("https://x/1")),
                cardOf("1", content = button("https://x/2")),
                cardOf("1", ""","data":{"k":"1"}"""),
                cardOf("1", ""","data":{"k":"2"}"""),
                cardOf("1", ""","pinned":true"""),
                cardOf("1", ""","category":"c""""),
                cardOf("1", ""","expiresAt":"2036-01-01T00:00:00Z""""),
            )
        versions.forEachIndexed { i, card ->
            answer(card)
            refresh()
            assertEquals(card, i + 2, told)
            answer(card) // the same card in a new answer
            now += HOUR
            refresh()
            assertEquals(card, i + 2, told)
        }
    }

    @Test
    fun `before initialize the inbox is empty and calls do nothing`() {
        val early = ArselInbox(main = { it() })
        early.addListener { }
        val answers = mutableListOf<Boolean>()
        early.refresh { answers += it }
        assertEquals(listOf(false), answers)
        early.markRead("1")
        assertEquals(0, early.snapshot.cards.size)
    }

    // --- helpers ---

    private fun answer(vararg cards: String) {
        val version = "v${++versions}"
        backend.inbox = { Answer(200, inboxOf(*cards, version = version)) }
    }

    private var versions = 0

    private fun shown() = inbox.snapshot.cards.map { it.id }

    private fun unsent() = InboxState.fromJson(file.readText())!!.unsent.size

    private fun logout() {
        store.clearIdentity()
        engine.onPersonChanged()
    }

    private fun registered() {
        store.registeredPerson = store.anonymousId
        store.confirmRebind(store.anonymousId)
    }

    private fun refresh() = sync(InboxEngine.Reason.USER)

    private fun sync(reason: InboxEngine.Reason): Boolean {
        var ok = false
        val done = CountDownLatch(1)
        engine.sync(reason) {
            ok = it
            done.countDown()
        }
        assertTrue(done.await(WAIT_S, TimeUnit.SECONDS))
        return ok
    }

    private fun refreshLater() = CountDownLatch(1).also { done -> inbox.refresh { done.countDown() } }

    private fun onNetwork() = runBlocking { engine.onNetwork() }

    private fun waitFor(condition: () -> Boolean) {
        repeat(POLLS) { if (!condition()) Thread.sleep(POLL_MS) }
        assertTrue(condition())
    }

    private companion object {
        const val NOW = 1_798_000_000_000L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        const val TIMEOUT_MS = 5_000L
        const val WAIT_S = 10L
        const val POLLS = 250
        const val POLL_MS = 20L
        const val MOST_ACTIONS = 50
    }
}
