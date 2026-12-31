package sa.arsel.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sa.arsel.core.inbox.InboxEngine
import sa.arsel.core.net.InboxWorker
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeBackend.Answer
import sa.arsel.core.testing.FakeBackend.Companion.cardOf
import sa.arsel.core.testing.FakeBackend.Companion.inboxOf
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.FakeWorkManager
import sa.arsel.core.testing.PrefsContext
import sa.arsel.core.testing.drain
import sa.arsel.core.testing.settle
import sa.arsel.core.testing.showApp
import sa.arsel.core.testing.startRegistry
import sa.arsel.core.testing.stopRegistry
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
        stopRegistry()
        FakeWorkManager.remove()
        backend.close()
    }

    private fun start(isRegistered: Boolean = true) {
        startRegistry(prefs, backend.url)
        if (!isRegistered) return
        with(Registry.store) {
            deviceSecret = "good"
            confirmRegistration(anonymousId, null)
            backend.secrets[installationId] = "good"
        }
    }

    @Test
    fun `naming the same person again does not ask for a list that is fresh`() {
        start()
        showApp()
        Arsel.identify(externalId = "A")
        drain(prefs)
        waitFor { lists() == 1 }
        repeat(3) { Arsel.identify(externalId = "A") }
        drain(prefs)
        settle()
        assertEquals(1, lists())
    }

    @Test
    fun `the list waits for the identity, and loads by itself once the server had time to take it in`() {
        start()
        showApp()
        backend.eventsAreDown = true
        Arsel.identify(externalId = "A")
        assertFalse(refresh())
        drain(prefs)
        assertFalse(refresh())
        assertEquals(0, lists())

        backend.eventsAreDown = false
        backend.inbox = { Answer(200, inboxOf(cardOf("for-a"))) }
        Registry.store.retryNotBeforeMs = 0
        val sentAt = System.currentTimeMillis()
        drain(prefs)
        waitFor { shown() == listOf("for-a") }
        assertTrue(System.currentTimeMillis() - sentAt >= ArselStore.IAM_SETTLE_MS)
    }

    @Test
    fun `a list from before the identity counts as old after a restart`() {
        start()
        backend.inbox = { Answer(200, inboxOf(cardOf("before"))) }
        assertTrue(refresh())
        Thread.sleep(2)
        prefs.edit().putLong(ArselStore.KEY_IAM_NOT_BEFORE, System.currentTimeMillis()).commit()
        stopRegistry()
        startRegistry(prefs, backend.url)
        assertEquals(listOf("before"), shown())
        backend.inbox = { Answer(200, inboxOf(cardOf("after"), version = "v2")) }

        Registry.inbox.onForeground()

        waitFor { shown() == listOf("after") }
    }

    @Test
    fun `the one-time repair, a change of person and a logout empty it, a first login does not`() {
        backend.inbox = { Answer(200, inboxOf(cardOf("1"))) }
        start()
        assertTrue(refresh())
        Arsel.identify(externalId = "A")
        assertEquals(listOf("1"), shown())

        stopRegistry()
        prefs.edit().remove(ArselStore.KEY_IDENTITY_REPAIRED).commit()
        startRegistry(prefs, backend.url)
        assertEquals("A", Registry.store.externalId)
        assertEquals("repaired", emptyList<String>(), shown())

        for (next in listOf({ Arsel.identify(externalId = "B") }, { Arsel.reset() })) {
            with(Registry.store) { confirmRegistration(anonymousId, null) }
            prefs.edit().remove(ArselStore.KEY_IAM_NOT_BEFORE).commit()
            assertTrue(refresh())
            assertEquals(listOf("1"), shown())
            next()
            assertEquals(emptyList<String>(), shown())
        }
    }

    @Test
    fun `ten cards marked over three seconds online are few requests`() {
        val counts =
            listOf(false, true).map { hasWorker ->
                val worker = InboxWorker.UNIQUE_WORK to { InboxWorker(context, workerParameters()) }
                FakeWorkManager.install(if (hasWorker) mapOf(worker) else emptyMap())
                start()
                val cards = (1..10).map { cardOf("$hasWorker$it") }.toTypedArray()
                backend.inbox = { Answer(200, inboxOf(*cards)) }
                backend.actions = {
                    Thread.sleep(80) // a mobile network
                    Answer(200, "{}")
                }
                Registry.inbox.sync(InboxEngine.Reason.USER)
                waitFor { "${hasWorker}1" in shown() }
                val before = backend.attempts("actions")
                repeat(10) {
                    Arsel.inbox.markViewed("$hasWorker${it + 1}")
                    Thread.sleep(300)
                }
                waitFor {
                    backend.calls.filter { it.path.endsWith("/actions") }.sumOf { it.body.getJSONArray("actions").length() } >= 10
                }
                Thread.sleep(300)
                (backend.attempts("actions") - before).also {
                    stopRegistry()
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

    private fun shown() = Arsel.inbox.snapshot.cards.map { it.id }

    /** Whether a list was asked for. The callback needs a main thread, which there is none of here. */
    private fun refresh(): Boolean {
        val before = lists()
        Registry.inbox.sync(InboxEngine.Reason.USER)
        waitFor { !InboxEngine::class.java.getDeclaredField("running").apply { isAccessible = true }.getBoolean(Registry.inbox) }
        return lists() > before
    }

    private fun lists() = backend.calls.count { it.path.contains("/app-inbox/messages") }

    private fun waitFor(condition: () -> Boolean) {
        repeat(500) { if (!condition()) Thread.sleep(20) }
        assertTrue(condition())
    }
}
