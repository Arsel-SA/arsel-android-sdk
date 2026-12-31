package sa.arsel.core.net

import androidx.work.ListenableWorker
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sa.arsel.core.Arsel
import sa.arsel.core.Registry
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.drain
import sa.arsel.core.testing.settle
import sa.arsel.core.testing.startRegistry
import sa.arsel.core.testing.stopRegistry

/** The inbox needs a registered phone, with or without a push token. */
class TokenlessDeviceTest {
    private val prefs = FakeSharedPreferences()
    private val backend = FakeBackend()
    private val store get() = Registry.store
    private var wakeUps = 0

    @Before
    fun setUp() {
        startRegistry(prefs, backend.url)
        run()
        backend.calls.clear()
    }

    @After
    fun tearDown() {
        stopRegistry()
        backend.close()
    }

    @Test
    fun `a phone without a push token registers once, and again when one comes`() {
        Arsel.optOut()
        Registry.controller.syncDeviceState()
        run()
        openEveryHour(days = DAYS)

        assertEquals(DAYS * 24, events("hour").size)
        assertEquals(0, wakeUps)
        assertEquals(listOf("subscriptions", "unsubscribe"), deviceCalls())
        assertEquals(0, backend.tokenRegistrations().size)
        assertEquals(ArselStore.STATUS_REVOKED, store.subscriptionStatus)

        Arsel.setPushToken("fcm-1")
        run()
        assertEquals(listOf("subscriptions", "unsubscribe", "subscriptions"), deviceCalls())
        assertEquals("fcm-1", backend.registrations().last().body.getString("deviceToken"))
        assertTrue(store.getRequests().isEmpty())
        openEveryHour(days = 1)
        assertEquals("nothing left to say", 2, backend.registrations().size)
    }

    /** A server that needs a token answers 400, and must not be asked without end. */
    @Test
    fun `an older server is asked a few times per opening by a phone without a token`() {
        backend.tokenIsRequired = true
        repeat(DAYS * 24) {
            pass(3_600_000)
            Registry.controller.syncDeviceState()
            Arsel.inbox.refresh()
            Arsel.track("hour$it")
            run()
        }

        assertEquals(DAYS * 24, events("hour").size)
        assertEquals(0, wakeUps)
        assertTrue("${backend.registrations().size}", backend.registrations().size <= 2 * DAYS * 24)
        assertEquals(0, backend.calls.count { it.path.contains("/app-inbox/") })
    }

    @Test
    fun `an older server is asked once, however often the inbox is opened`() {
        backend.tokenIsRequired = true
        repeat(5) {
            Arsel.inbox.refresh()
            run()
        }
        assertEquals(1, backend.registrations().size)
    }

    @Test
    fun `with push switched off the phone registers at once and its token waits`() {
        backend.pushIsOff = true
        Arsel.setPushToken("fcm-1")
        run()
        assertEquals("secret-of-${store.installationId}", store.deviceSecret)
        assertEquals(listOf(true, false), backend.registrations().map { it.body.has("deviceToken") })

        Arsel.optOut()
        openEveryHour(days = 1)
        assertEquals(1, backend.attempts("unsubscribe"))
        assertEquals("only the token is tried again", 1, backend.registrations().size - backend.tokenRegistrations().size)
        assertTrue("${backend.tokenRegistrations().size}", backend.tokenRegistrations().size <= 25)

        backend.pushIsOff = false
        openEveryHour(days = 1)
        assertTrue(store.getRequests().isEmpty())
        assertEquals(false, store.registeredWithoutToken)
    }

    @Test
    fun `with push switched off a logout still moves the phone at once`() {
        backend.pushIsOff = true
        Arsel.setPushToken("fcm-1")
        run()
        Arsel.reset()
        run()

        assertEquals(store.anonymousId, backend.registrations().last().body.getString("anonymousId"))
        assertEquals(false, store.rebindPending)
    }

    @Test
    fun `a registration without a token that is refused for now is tried again after that wait`() {
        backend.pushIsOff = true
        backend.refuses = { if (it.path.endsWith("/push/subscriptions") && !it.body.has("deviceToken")) 429 else null }
        backend.retryAfterSeconds = { 60 }
        Arsel.setPushToken("fcm-1")
        run()
        assertNull(store.deviceSecret)

        backend.refuses = { null }
        pass(91_000)
        run()

        assertEquals("secret-of-${store.installationId}", store.deviceSecret)
    }

    @Test
    fun `a logout during a registration without a token does not make the next person wait`() {
        backend.pushIsOff = true
        var isOut = false
        backend.onCall = {
            if (!isOut && it.path.endsWith("/push/subscriptions") && !it.body.has("deviceToken")) {
                isOut = true
                Arsel.reset()
                settle()
            }
        }
        Arsel.reset()
        Arsel.setPushToken("fcm-1")
        run()

        assertTrue(isOut)
        assertFalse(store.rebindPending)
        assertEquals(store.anonymousId, store.registeredPerson)
    }

    @Test
    fun `a refused registration that names nobody waits too`() {
        backend.pushIsOff = true
        val body = """{"installationId":"${store.installationId}","deviceToken":"fcm-1"}"""
        store.addRequest(QueuedRequest("r1", "/api/v1/orgs/pub_x/push/subscriptions", body, "register", AuthMode.NONE, now()))
        run()

        assertEquals("with the token and without it, once", 2, backend.registrations().size)
        assertTrue(store.deviceNotBeforeMs > now())
    }

    @Test
    fun `a new installation the server has not taken yet goes on without the token once push is off`() {
        Arsel.setPushToken("fcm-1")
        run()
        val old = store.installationId
        store.deviceSecret = null
        backend.refuses = { if (it.body.optString("installationId") != old) 500 else null }
        Registry.controller.syncDeviceState()
        run()
        val asked = backend.registrations().last().body.getString("installationId")
        assertNotEquals(old, asked)

        backend.refuses = { null }
        backend.pushIsOff = true
        pass(2 * 3_600_000)
        Registry.controller.syncDeviceState()
        run()

        assertEquals(asked, store.installationId)
        assertEquals("secret-of-$asked", store.deviceSecret)
        assertNull(store.unconfirmedRenewal)
    }

    @Test
    fun `a logout while push is off leaves the next person registered once push is back`() {
        Arsel.setPushToken("fcm-1")
        run()
        val old = store.installationId
        backend.pushIsOff = true
        store.deviceSecret = null
        Registry.controller.syncDeviceState()
        run()
        assertNotEquals(old, store.installationId)
        Arsel.reset()
        run()

        backend.pushIsOff = false
        backend.calls.clear()
        openEveryHour(days = 1)

        val sent = backend.registrations().map { it.body }
        assertEquals(listOf(old, store.installationId), sent.map { it.getString("installationId") })
        assertEquals(listOf(false, true), sent.map { it.has("deviceToken") })
        assertEquals(setOf(store.anonymousId), sent.map { it.getString("anonymousId") }.toSet())
        assertNull(store.tokenHolder)
    }

    @Test
    fun `with push switched off a lost secret is replaced`() {
        backend.pushIsOff = true
        Arsel.setPushToken("fcm-1")
        run()
        backend.secrets.clear()
        Arsel.optOut()
        run()
        openEveryHour(days = 1)

        assertEquals(backend.secrets[store.installationId], store.deviceSecret)
        assertEquals(ArselStore.STATUS_REVOKED, store.subscriptionStatus)
    }

    /** An earlier version may never have registered the current anonymous id. */
    @Test
    fun `updated from an older SDK the phone registers once before it opens the inbox`() {
        listOf(false, true).forEach { pushIsOff ->
            backend.pushIsOff = false
            Arsel.setPushToken("fcm-1")
            run()
            prefs.edit().remove(ArselStore.KEY_REGISTERED_PERSON).putString(ArselStore.KEY_REG_HASH, "of the older version").commit()
            backend.calls.clear()
            backend.pushIsOff = pushIsOff

            Registry.controller.syncDeviceState()
            Arsel.inbox.refresh()
            run()
            Arsel.inbox.refresh()
            run()

            val routes = backend.calls.map { it.path.substringBefore('?').substringAfterLast('/') }
            assertTrue("$routes", "messages" in routes)
            assertTrue("$routes", routes.indexOf("messages") > routes.lastIndexOf("subscriptions"))
            assertEquals(store.anonymousId, backend.registrations().last().body.getString("anonymousId"))
            assertEquals("$routes", if (pushIsOff) 2 else 1, backend.registrations().size)
        }
    }

    @Test
    fun `a phone Firebase gives no token waits for one only the first time`() {
        Arsel.fcmBridge =
            object : Arsel.FcmBridge {
                override fun requestCurrentToken() = Unit
            }
        try {
            Registry.controller.syncDeviceState()
            run()
            assertEquals(1, backend.registrations().size)
            val before = System.nanoTime()
            Arsel.reset()
            run()
            assertTrue(System.nanoTime() - before < 2_000_000_000L)
            assertEquals(store.anonymousId, backend.registrations().last().body.getString("anonymousId"))
        } finally {
            Arsel.fcmBridge = null
        }
    }

    @Test
    fun `a repair that failed is tried again by the next opening and by refresh`() {
        listOf({ Registry.controller.syncDeviceState() }, { Arsel.inbox.refresh() }).forEach { again ->
            Arsel.setPushToken("fcm-1")
            run()
            backend.secrets.clear()
            backend.registrationIsDown = true
            Arsel.inbox.refresh()
            run()
            assertTrue(store.secretRefused)

            backend.registrationIsDown = false
            pass(3_600_000)
            // As if the queue had given up meanwhile.
            store.removeRequests(store.getRequests().map { it.id }.toSet())
            backend.calls.clear()
            again()
            run()

            assertEquals(false, store.secretRefused)
            assertTrue(backend.calls.any { it.path.contains("/app-inbox/messages") && it.secret == store.deviceSecret })
        }
    }

    /** An app with push: the token is asked for first, so there is one registration, as ever. */
    @Test
    fun `a token on its way is waited for`() {
        Arsel.fcmBridge =
            object : Arsel.FcmBridge {
                override fun requestCurrentToken() {
                    Registry.scope.launch {
                        delay(TOKEN_TAKES_MS)
                        Arsel.setPushToken("fcm-1")
                    }
                }
            }
        try {
            Registry.controller.syncDeviceState()
            run()
        } finally {
            Arsel.fcmBridge = null
        }
        assertEquals(listOf("fcm-1"), backend.registrations().map { it.body.optString("deviceToken") })
    }

    private fun now() = System.currentTimeMillis()

    private fun deviceCalls() = backend.calls.filter { it.path.contains("/push/") }.map { it.path.substringAfterLast('/') }

    private fun openEveryHour(days: Int) =
        repeat(days * 24) {
            pass(3_600_000)
            Registry.controller.syncDeviceState()
            Arsel.track("hour$it")
            run()
        }

    /** The drains WorkManager would run now. */
    private fun run() =
        repeat(3) {
            settle()
            if (drain(prefs) == ListenableWorker.Result.retry()) wakeUps++
            settle()
        }

    /** Moves the clock on, which here is moving everything the SDK wrote down back. */
    private fun pass(ms: Long) {
        listOf(
            ArselStore.KEY_RETRY_NOT_BEFORE,
            ArselStore.KEY_DEVICE_NOT_BEFORE,
            ArselStore.KEY_RECOVERY_AT,
            ArselStore.KEY_RENEWED_AT,
        ).filter(prefs::contains).forEach { prefs.edit().putLong(it, prefs.getLong(it, 0) - ms).commit() }
        val aged = store.getRequests().map { it.copy(createdAtMs = it.createdAtMs - ms) }
        prefs.edit().putString(ArselStore.KEY_QUEUE, QueuedRequest.listToJson(aged)).commit()
    }

    private fun events(prefix: String) =
        backend.calls.filter { it.path == ArselStore.EVENTS_PATH && it.body.optString("event").startsWith(prefix) }

    private companion object {
        const val DAYS = 3
        const val TOKEN_TAKES_MS = 100L
    }
}
