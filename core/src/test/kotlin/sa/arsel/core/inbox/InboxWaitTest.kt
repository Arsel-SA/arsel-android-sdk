package sa.arsel.core.inbox

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sa.arsel.core.log.ArselLog
import sa.arsel.core.log.LogLevel
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeBackend.Answer
import sa.arsel.core.testing.FakeBackend.Companion.cardOf
import sa.arsel.core.testing.FakeBackend.Companion.inboxOf
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.drain
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** What ends a wait of the inbox and what does not, over real HTTP with a clock the test moves. */
class InboxWaitTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val prefs = FakeSharedPreferences()
    private val store = ArselStore(prefs)
    private val inbox = ArselInbox()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var backend: FakeBackend
    private lateinit var file: File
    private lateinit var engine: InboxEngine

    @Volatile private var now = NOW

    @Volatile private var workAsked = 0

    @Volatile private var registrationsAsked = 0

    @Before
    fun setUp() {
        backend = FakeBackend()
        file = File(folder.root, "inbox.json")
        store.baseUrl = backend.url
        store.clientKey = "pub_x"
        store.networkTimeoutMs = 5_000L
        store.deviceSecret = "good"
        store.registeredPerson = store.anonymousId
        backend.secrets[store.installationId] = "good"
        engine =
            InboxEngine(
                inbox, store, file, scope, ArselLog(LogLevel.NONE), { it() }, { registrationsAsked++ }, { workAsked++ }, { now },
            ).also { inbox.engine = it }
        answer(cardOf("1"))
        assertTrue(refresh())
    }

    @After
    fun tearDown() {
        scope.cancel()
        backend.close()
    }

    // --- offline for a while with the app alive ---

    @Test
    fun `the worker sends what was done offline as soon as there is a network`() {
        elevenMinutesOffline()
        inbox.markRead("1")
        assertTrue(onNetwork())
        assertEquals(1, backend.attempts("actions"))
    }

    @Test
    fun `the worker asks for an old list too when nothing is left to send`() {
        elevenMinutesOffline()
        assertTrue("without an action nothing else asks for the worker", workAsked > 0)
        answer(cardOf("2"))
        assertTrue(onNetwork())
        assertEquals(listOf("2"), shown())
        val calls = backend.calls.size
        assertTrue(onNetwork())
        assertEquals("nothing left to do", calls, backend.calls.size)
    }

    @Test
    fun `the app coming to the front asks for the list after a time offline`() {
        elevenMinutesOffline()
        answer(cardOf("2"))
        engine.onForeground()
        settle()
        assertEquals(listOf("2"), shown())
    }

    @Test
    fun `a logout after a time offline still sends what the last person did`() {
        elevenMinutesOffline()
        inbox.markRead("1")
        store.clearIdentity()
        engine.onPersonChanged()
        waitFor { backend.attempts("actions") == 1 }
    }

    @Test
    fun `a wait the server caused still holds for the worker and the foreground`() {
        listOf(Answer(429, "{}", 300), Answer(503, "{}", 300), Answer(503, "{}"), Answer(404, "{}")).forEach { refusal ->
            now += 2 * HOUR
            answer(cardOf("1"))
            assertTrue(refresh())
            backend.inbox = { refusal }
            now += HOUR
            assertFalse(refresh())
            inbox.markViewed("1")
            val calls = backend.calls.size
            onNetwork()
            engine.onForeground()
            settle()
            assertEquals("${refusal.code}", calls, backend.calls.size)
            engine = restarted()
        }
    }

    // --- a late refusal of a secret that was replaced meanwhile ---

    @Test
    fun `a late refusal of the old secret leaves the new one alone`() {
        // Renewed a while ago, so another registration brings no secret within the hour.
        store.adoptInstallation(store.installationId, "good", System.currentTimeMillis())
        backend.secrets.clear() // the server lost this phone
        val isFirst = AtomicBoolean(true)
        backend.onCall = {
            // The queue registers the phone again while the inbox still waits for its answer.
            if (it.path.contains("/app-inbox/") && isFirst.getAndSet(false)) {
                store.addRequest(registration())
                drain(prefs)
            }
        }
        now += HOUR
        refresh()
        val minted = "secret-of-${store.installationId}"
        assertEquals("the phone has the new secret", minted, store.deviceSecret)

        repeat(registrationsAsked) {
            store.deviceNotBeforeMs = 0
            store.addRequest(registration())
            drain(prefs)
        }
        assertFalse("still refused after registering again", store.secretRefused)
        assertEquals(0, registrationsAsked)
        answer(cardOf("2"))
        engine.onRegistered()
        settle()
        assertEquals(listOf("2"), shown())
    }

    /** What the docs should say: false, and the list comes by itself. */
    @Test
    fun `the first refresh after an install answers false and the listener gets the list`() {
        store.deviceSecret = null
        var told = 0
        inbox.addListener { told = it.cards.size }
        answer(cardOf("1"), cardOf("2"))
        assertFalse(refresh())
        store.deviceSecret = "good"
        engine.onRegistered()
        waitFor { told == 2 }
    }

    @Test
    fun `a second refusal of the same secret asks for no second registration`() {
        backend.secrets.clear()
        backend.onCall = { store.secretRefused = true } // as the queue does when it hears it first
        now += HOUR
        refresh()
        assertEquals(0, registrationsAsked)
        assertEquals(0, store.deviceRefusals)
    }

    // --- the server's wait and the one early try ---

    @Test
    fun `an early refresh that fails does not end the server's wait`() {
        backend.inbox = { Answer(429, "{}", 300) }
        now += HOUR
        assertFalse(refresh())
        backend.inbox = { Answer(503, "{}") }
        now += 10_000
        assertFalse(refresh()) // the early try

        val calls = backend.calls.size
        now += 280_000
        sync(InboxEngine.Reason.DUE)
        engine.onForeground()
        settle()
        onNetwork()
        assertEquals("by itself", calls, backend.calls.size)
        refresh()
        assertEquals("a second early try", calls, backend.calls.size)

        now += 11_000
        answer(cardOf("1"))
        assertTrue("the wait does end", sync(InboxEngine.Reason.CHANGED))
    }

    @Test
    fun `an action that arrives during the server's wait does not end it`() {
        backend.inbox = { Answer(429, "{}", 300) }
        now += HOUR
        assertFalse(refresh())
        inbox.markRead("1")
        backend.inbox = { Answer(503, "{}") }
        assertFalse(refresh())
        assertEquals("the early try sent it", 1, backend.attempts("actions"))

        val calls = backend.calls.size
        now += 290_000
        sync(InboxEngine.Reason.CHANGED)
        refresh()
        assertEquals(calls, backend.calls.size)
        now += 11_000
        answer(cardOf("1"))
        assertTrue(refresh())
    }

    /** After a long time offline the next wait of our own is an hour. It must not take the server's place. */
    @Test
    fun `an early refresh without an answer leaves the server's wait as it is`() {
        backend.inbox = { Answer(503, "{}") }
        repeat(6) {
            now += HOUR
            refresh()
        }
        backend.inbox = { Answer(429, "{}", 300) }
        now += HOUR
        refresh()
        val before = file.readText()
        store.baseUrl = DEAD
        now += 10_000
        repeat(3) { assertFalse(refresh()) }

        assertEquals(before, file.readText())
        store.baseUrl = backend.url
        answer(cardOf("2"))
        now += 291_000
        engine.onForeground()
        settle()
        assertEquals(listOf("2"), shown())
    }

    @Test
    fun `the first refusal after a time offline waits as a first one`() {
        elevenMinutesOffline()
        backend.inbox = { Answer(503, "{}") }
        engine.onForeground()
        settle()
        assertEquals(5_000L, InboxState.fromJson(file.readText())!!.waitMs)
    }

    @Test
    fun `tries without an answer do not lengthen the next wait after a server failure`() {
        now += HOUR
        backend.inbox = { Answer(503, "{}") }
        refresh()
        store.baseUrl = DEAD
        repeat(4) { refresh() }
        now += 5_000
        store.baseUrl = backend.url
        assertFalse(sync(InboxEngine.Reason.DUE))
        assertEquals(10_000L, InboxState.fromJson(file.readText())!!.waitMs)
    }

    // --- a list that was asked for and did not come ---

    @Test
    fun `a refresh that failed is made up for, however new the list is`() {
        listOf(null, Answer(503, "{}")).forEach { failure ->
            answer(cardOf("1"))
            assertTrue(refresh())
            if (failure == null) store.baseUrl = DEAD else backend.inbox = { failure }
            assertFalse(refresh())
            store.baseUrl = backend.url
            answer(cardOf("2"))
            engine = restarted() // the app was closed meanwhile
            now += 6_000
            assertTrue(sync(InboxEngine.Reason.DUE))
            assertEquals("after ${failure?.code ?: "no answer"}", listOf("2"), shown())
            val calls = backend.calls.size
            assertTrue(sync(InboxEngine.Reason.DUE))
            assertEquals("only until it came", calls, backend.calls.size)
        }
    }

    @Test
    fun `a login during a server wait gets its list when the wait ends`() {
        backend.inbox = { Answer(429, "{}", 60) }
        assertFalse(sync(InboxEngine.Reason.USER))
        engine = restarted()
        file.writeText(InboxState.fromJson(file.readText())!!.copy(isListWanted = false).toJson())
        engine = restarted()
        assertFalse(sync(InboxEngine.Reason.CHANGED))
        answer(cardOf("2"))
        now += 60_000
        assertTrue(sync(InboxEngine.Reason.DUE))
        assertEquals(listOf("2"), shown())
    }

    // --- a server wait outlives the process and the person ---

    @Test
    fun `an app that starts during a server wait asks when the wait ends`() {
        now += HOUR
        val saved = InboxState.fromJson(file.readText())!!
        file.writeText(saved.copy(waitMs = 1_000, waitFromMs = now, throttled = 1).toJson())
        answer(cardOf("2"))
        engine = restarted()
        val calls = backend.calls.size
        engine.onForeground()
        settle()
        assertEquals("not before", calls, backend.calls.size)
        now += 1_000
        waitFor { shown() == listOf("2") }
    }

    @Test
    fun `a server wait goes on after a logout, for the next person too`() {
        backend.inbox = { Answer(429, "{}", 300) }
        assertFalse(refresh())
        store.clearIdentity()
        engine.onPersonChanged()
        assertEquals(emptyList<String>(), shown())
        assertFalse("nothing of the last person stays", file.exists() && "title 1" in file.readText())
        store.registeredPerson = store.anonymousId
        store.confirmRebind(store.anonymousId)

        answer(cardOf("2"))
        val calls = backend.calls.size
        engine.onRegistered()
        settle()
        engine = restarted()
        engine.onForeground()
        settle()
        assertEquals("asked during the wait", calls, backend.calls.size)
        now += 300_000
        assertTrue(sync(InboxEngine.Reason.DUE))
        assertEquals(listOf("2"), shown())
    }

    // --- helpers ---

    /** The server never answers. Tries again each time its own wait is over, as the app's timer does. */
    private fun elevenMinutesOffline() {
        store.baseUrl = DEAD
        now += HOUR
        val start = now
        while (now - start < 11 * 60_000) {
            assertFalse(sync(InboxEngine.Reason.DUE))
            val wait = InboxState.fromJson(file.readText())!!.waitMs
            if (now + wait - start > 11 * 60_000) {
                now += 60_000
                break
            }
            now += wait
        }
        store.baseUrl = backend.url
    }

    private fun restarted() =
        InboxEngine(
            inbox, store, file, scope, ArselLog(LogLevel.NONE), { it() }, { registrationsAsked++ }, { workAsked++ }, { now },
        ).also { inbox.engine = it }

    private fun registration() =
        QueuedRequest(
            id = UUID.randomUUID().toString(),
            path = "/api/v1/orgs/pub_x/push/subscriptions",
            body = """{"installationId":"${store.installationId}","anonymousId":"${store.anonymousId}","deviceToken":"t"}""",
            dedupeKey = "register",
            authMode = AuthMode.NONE,
            createdAtMs = System.currentTimeMillis(),
        )

    private var versions = 0

    private fun answer(vararg cards: String) {
        val version = "v${++versions}"
        backend.inbox = { Answer(200, inboxOf(*cards, version = version)) }
    }

    private fun shown() = inbox.snapshot.cards.map { it.id }

    private fun refresh() = sync(InboxEngine.Reason.USER)

    private fun sync(reason: InboxEngine.Reason): Boolean {
        var ok = false
        val done = CountDownLatch(1)
        engine.sync(reason) {
            ok = it
            done.countDown()
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        return ok
    }

    private fun onNetwork() = runBlocking { engine.onNetwork() }

    /** Every sync asked for so far is over. */
    private fun settle() = waitFor { !(RUNNING.get(engine) as Boolean) }

    private fun waitFor(condition: () -> Boolean) {
        repeat(150) { if (!condition()) Thread.sleep(20) }
        assertTrue(condition())
    }

    private companion object {
        const val NOW = 1_798_000_000_000L
        const val HOUR = 3_600_000L
        const val DEAD = "http://127.0.0.1:1"
        val RUNNING = InboxEngine::class.java.getDeclaredField("running").apply { isAccessible = true }
    }
}
