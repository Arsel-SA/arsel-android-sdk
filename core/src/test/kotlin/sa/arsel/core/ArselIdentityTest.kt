package sa.arsel.core

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sa.arsel.core.log.LogLevel
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.PrefsContext
import sa.arsel.core.testing.drain
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Logout and a change of person through the public functions. */
class ArselIdentityTest {
    private val prefs = FakeSharedPreferences()
    private lateinit var backend: FakeBackend

    @Before
    fun setUp() {
        backend = FakeBackend()
        Registry.init(PrefsContext(prefs), ArselConfig.Builder("pub_x", backend.url).logLevel(LogLevel.NONE).build())
    }

    /** The registry outlives a test class, and other classes rely on it not being there. */
    @After
    fun tearDown() {
        Registry::class.java.getDeclaredField("initialized").apply { isAccessible = true }.setBoolean(Registry, false)
        backend.close()
    }

    @Test
    fun `identify as somebody else is a logout first`() {
        Arsel.identify(externalId = "A", email = "a@example.com")
        val anonymousOfA = Registry.store.anonymousId
        Registry.store.inAppCatalogue = FakeBackend.bundleOf("for-a")

        Arsel.identify(externalId = "B")

        assertNotEquals(anonymousOfA, Registry.store.anonymousId)
        assertTrue(Registry.store.rebindPending)
        assertNull(Registry.store.identifiedEmail)
        assertNull(Registry.store.inAppCatalogue)
        assertEquals("B", Registry.store.externalId)
    }

    /** A slow request must not hold the logout up: killed in that time, the app would start as the last person. */
    @Test
    fun `a logout is on disk when reset returns, also while a slow request runs`() {
        Arsel.identify(externalId = "A")
        val anonymousOfA = Registry.store.anonymousId
        val onTheWire = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        backend.onCall = {
            onTheWire.countDown()
            letGo.await(WAIT_S, TimeUnit.SECONDS)
        }
        val slow = thread { drain(prefs) }
        assertTrue(onTheWire.await(WAIT_S, TimeUnit.SECONDS))

        Arsel.reset()
        val restarted = ArselStore(prefs.afterKill())
        val wasStillRunning = slow.isAlive
        letGo.countDown()
        slow.join()

        assertTrue(wasStillRunning)
        assertNull(restarted.externalId)
        assertTrue(restarted.rebindPending)
        assertNotEquals(anonymousOfA, restarted.anonymousId)
    }

    @Test
    fun `a message on screen is closed when the person changes`() {
        var closed = 0
        Registry.inApp.closeShown = { closed += 1 }
        Arsel.identify(externalId = "A")
        assertEquals("the first login is the same person", 0, closed)
        Arsel.identify(externalId = "B")
        assertEquals(1, closed)
        Arsel.reset()
        assertEquals(2, closed)
    }

    @Test
    fun `an event belongs to whoever the calls before it named`() {
        Arsel.identify(externalId = "A")
        Arsel.track("of a")
        Arsel.identify(externalId = "B")
        Arsel.track("of b")
        Arsel.reset()
        Arsel.track("of nobody")

        val events =
            Registry.store.getRequests().map {
                JSONObject(
                    it.body,
                )
            }.filter { it.has("event") }.associateBy { it.getString("event") }
        assertEquals("A", events.getValue("of a").getString("external_id"))
        assertEquals("B", events.getValue("of b").getString("external_id"))
        assertFalse(events.getValue("of nobody").has("external_id"))
        assertEquals(3, listOf("of a", "of b", "of nobody").map { events.getValue(it).getString("anonymous_id") }.toSet().size)
    }

    @Test
    fun `a confirmed logout fetches the new person's in-app messages by itself`() {
        val store = Registry.store
        backend.secrets[store.installationId] = "good"
        store.deviceSecret = "good"
        backend.bundle = { FakeBackend.bundleOf("for-b") }
        Arsel.reset()
        assertTrue(backend.calls.isEmpty())
        store.addRequest(
            QueuedRequest(
                id = UUID.randomUUID().toString(),
                path = "/api/v1/orgs/pub_x/push/subscriptions",
                body = """{"installationId":"${store.installationId}","anonymousId":"${store.anonymousId}","deviceToken":"t"}""",
                dedupeKey = "register",
                authMode = AuthMode.NONE,
                createdAtMs = System.currentTimeMillis(),
            ),
        )

        drain(prefs)

        repeat(POLLS) { if (store.inAppCatalogue == null) Thread.sleep(POLL_MS) }
        assertEquals(FakeBackend.bundleOf("for-b"), store.inAppCatalogue)
    }

    private companion object {
        const val WAIT_S = 10L
        const val POLLS = 250
        const val POLL_MS = 20L
    }
}
