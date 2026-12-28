package sa.arsel.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sa.arsel.core.inbox.InboxEngine
import sa.arsel.core.log.LogLevel
import sa.arsel.core.net.InboxWorker
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeBackend.Answer
import sa.arsel.core.testing.FakeBackend.Companion.cardOf
import sa.arsel.core.testing.FakeBackend.Companion.inboxOf
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.FakeWorkManager
import sa.arsel.core.testing.PrefsContext
import sa.arsel.core.testing.drain
import sa.arsel.core.testing.workerParameters

/** The inbox and the registration through the public functions, with a stand-in for WorkManager. */
class ArselInboxTest {
    private val prefs = FakeSharedPreferences()
    private val context = PrefsContext(prefs)
    private lateinit var backend: FakeBackend

    @Before
    fun setUp() {
        backend = FakeBackend()
        FakeWorkManager.install()
    }

    @After
    fun tearDown() {
        Registry::class.java.getDeclaredField("initialized").apply { isAccessible = true }.setBoolean(Registry, false)
        Arsel.fcmBridge = null
        Arsel.inbox.engine = null
        FakeWorkManager.remove()
        backend.close()
    }

    private fun start(isRegistered: Boolean = true) {
        Registry.init(context, ArselConfig.Builder("pub_x", backend.url).logLevel(LogLevel.NONE).build())
        if (!isRegistered) return
        with(Registry.store) {
            deviceSecret = "good"
            registeredPerson = anonymousId
            backend.secrets[installationId] = "good"
        }
    }

    @Test
    fun `naming the same person again does not ask for a list that is fresh`() {
        start()
        backend.inbox = { Answer(200, inboxOf(cardOf("1"))) }
        Arsel.identify(externalId = "A")
        settle()
        assertEquals("the first login does", 1, lists())
        repeat(3) {
            Arsel.identify(externalId = "A")
            settle()
        }
        assertEquals(1, lists())
    }

    @Test
    fun `ten cards marked over three seconds online are few requests`() {
        val counts =
            listOf(false, true).map { hasWorker ->
                val worker = InboxWorker.UNIQUE_WORK to { InboxWorker(context, workerParameters()) }
                FakeWorkManager.install(if (hasWorker) mapOf(worker) else emptyMap())
                start()
                val cards = (1..10).map { cardOf("$it") }.toTypedArray()
                backend.inbox = { Answer(200, inboxOf(*cards)) }
                backend.actions = {
                    Thread.sleep(80) // a mobile network
                    Answer(200, "{}")
                }
                Registry.inbox.sync(InboxEngine.Reason.USER)
                waitFor { Arsel.inbox.snapshot.cards.size == 10 }
                val before = backend.attempts("actions")
                repeat(10) {
                    Arsel.inbox.markViewed("${it + 1}")
                    Thread.sleep(300)
                }
                waitFor {
                    backend.calls.filter { it.path.endsWith("/actions") }.sumOf { it.body.getJSONArray("actions").length() } >= 10
                }
                Thread.sleep(300)
                (backend.attempts("actions") - before).also {
                    Registry::class.java.getDeclaredField("initialized").apply { isAccessible = true }.setBoolean(Registry, false)
                    Arsel.inbox.engine = null
                    backend.calls.clear()
                }
            }
        assertTrue("$counts", counts.all { it <= 2 })
    }

    @Test
    fun `core without push-fcm registers twice on the first start when the token comes later`() {
        start(isRegistered = false)
        Registry.controller.syncDeviceState()
        waitFor { Registry.store.getRequests().any { it.dedupeKey == "register" } }
        drain(prefs)
        Arsel.setPushToken("t")
        waitFor { Registry.store.getRequests().any { it.dedupeKey == "register" } }
        drain(prefs)
        assertEquals(listOf(false, true), backend.registrations().map { it.body.has("deviceToken") })
    }

    private fun lists() = backend.calls.count { it.path.contains("/app-inbox/messages") }

    /** Sync marks itself as running before it returns, so this is the end of every one asked for so far. */
    private fun settle() =
        waitFor { !InboxEngine::class.java.getDeclaredField("running").apply { isAccessible = true }.getBoolean(Registry.inbox) }

    private fun waitFor(condition: () -> Boolean) {
        repeat(300) { if (!condition()) Thread.sleep(20) }
        assertTrue(condition())
    }
}
