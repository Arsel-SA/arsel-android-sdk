package sa.arsel.core.net

import androidx.work.ListenableWorker
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sa.arsel.core.Arsel
import sa.arsel.core.ArselConfig
import sa.arsel.core.Registry
import sa.arsel.core.log.LogLevel
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.PrefsContext
import sa.arsel.core.testing.drain

/**
 * The server will not have this device, or it has no push token to register with. Events go on as if
 * nothing was wrong, and the device asks at its own pace. Through the public functions, with the drains
 * WorkManager would run.
 */
class RefusedDeviceTest {
    private val prefs = FakeSharedPreferences()
    private lateinit var backend: FakeBackend
    private val store get() = Registry.store
    private var drains = 0
    private var wakeUps = 0

    @Before
    fun setUp() {
        backend = FakeBackend()
        Registry.init(PrefsContext(prefs), ArselConfig.Builder("pub_x", backend.url).logLevel(LogLevel.NONE).build())
        run()
    }

    @After
    fun tearDown() {
        Registry::class.java.getDeclaredField("initialized").apply { isAccessible = true }.setBoolean(Registry, false)
        backend.close()
    }

    @Test
    fun `a phone without a push token registers once, and again when one comes`() {
        Arsel.optOut()
        Registry.controller.syncDeviceState()
        run()
        openEveryHour(days = 30)

        assertEquals(DAYS_30_HOURS, events("hour").size)
        assertEquals(0, wakeUps)
        assertEquals(listOf("subscriptions", "unsubscribe"), deviceCalls())
        assertEquals(0, backend.tokenRegistrations().size)
        assertTrue(store.optedOut)

        Arsel.setPushToken("fcm-1")
        run()
        assertEquals(listOf("subscriptions", "unsubscribe", "subscriptions"), deviceCalls())
        assertEquals("fcm-1", backend.registrations().last().body.getString("deviceToken"))
        assertTrue(store.getRequests().isEmpty())
        openEveryHour(days = 1)
        assertEquals("nothing left to say", 2, backend.registrations().size)
    }

    /** A server from before the inbox answers 400, and the phone must not ask it without end. */
    @Test
    fun `an older server is asked a few times per opening by a phone without a token`() {
        backend.tokenIsRequired = true
        repeat(30 * 24) {
            pass(3_600_000)
            Registry.controller.syncDeviceState()
            Arsel.inbox.refresh()
            Arsel.track("hour$it")
            run()
        }

        assertEquals(DAYS_30_HOURS, events("hour").size)
        assertEquals(0, wakeUps)
        assertTrue("${backend.registrations().size}", backend.registrations().size <= 2 * DAYS_30_HOURS)
        assertEquals(0, backend.calls.count { it.path.contains("/app-inbox/") })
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

    /** The server keeps the inbox under the anonymous id of a registration, which an earlier version may never have sent. */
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
            pass(600_000)
            // As if the queue had given up meanwhile.
            store.removeRequests(store.getRequests().map { it.id }.toSet())
            backend.calls.clear()
            again()
            run()

            assertEquals(false, store.secretRefused)
            assertTrue(backend.calls.any { it.path.contains("/app-inbox/messages") && it.secret == store.deviceSecret })
        }
    }

    @Test
    fun `an opt-out stays in force on a phone the server lost`() {
        listOf(false, true).forEach { onlyTheSecretIsLost ->
            Arsel.optOut()
            Registry.controller.syncDeviceState()
            run()
            assertTrue(store.installationId in backend.optedOut)
            pass(2 * 3_600_000L)
            if (onlyTheSecretIsLost) {
                store.deviceSecret = null
            } else {
                backend.secrets.clear()
                backend.optedOut.clear()
            }

            Arsel.inbox.refresh()
            run()
            run()

            assertTrue("$onlyTheSecretIsLost", store.installationId in backend.optedOut)
            assertEquals(ArselStore.STATUS_REVOKED, store.subscriptionStatus)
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

    @Test
    fun `an event tracked after a refused registration goes out at once`() {
        backend.refuseRegistrations()
        Arsel.setPushToken("fcm-1")
        run()
        listOf("first", "second").forEach {
            Arsel.track(it)
            run()
            assertEquals(1, events(it).size)
        }
        assertEquals(1, backend.tokenRegistrations().size)
        assertEquals(0, wakeUps)

        backend.pushIsOff = false
        pass(8_000)
        Arsel.track("third")
        run()
        assertEquals(2, backend.tokenRegistrations().size)
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `what depends on a refused registration waits in later drains too`() {
        Arsel.setPushToken("fcm-1")
        run()
        backend.refuseRegistrations()
        Arsel.reset()
        run()
        val engagement = store.getRequests().first().copy(id = "e", path = "/api/v1/orgs/pub_x/push/engagements", dedupeKey = null)
        store.addRequest(engagement.copy(authMode = AuthMode.DEVICE))
        run()
        assertEquals(0, backend.attempts("engagements"))
    }

    @Test
    fun `push switched off for a month costs one registration per opening`() {
        backend.refuseRegistrations()
        Arsel.setPushToken("fcm-1")
        Arsel.optOut()
        run()
        openEveryHour(days = 30)

        assertEquals(DAYS_30_HOURS, events("hour").size)
        assertTrue(backend.tokenRegistrations().size <= DAYS_30_HOURS + 1)
        assertEquals(0, backend.attempts("unsubscribe"))
        assertEquals(0, wakeUps)
        report("push off, 30 days, opted out")

        backend.pushIsOff = false
        openEveryHour(days = 1)
        assertEquals(1, backend.attempts("unsubscribe"))
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `a refused registration is asked for at its own pace however busy the app is`() {
        backend.refuseRegistrations()
        useEverySecond()

        assertTrue("${backend.attempts("subscriptions")}", backend.attempts("subscriptions") <= 40)
        report("push off, 1 hour of calls every second")
    }

    @Test
    fun `a server that refuses every secret it gives is asked at the device's own pace`() {
        Arsel.setPushToken("fcm-1")
        run()
        backend.calls.clear()
        backend.devicesAreRefused = true
        Arsel.optOut()
        useEverySecond()

        assertTrue("${backend.attempts("subscriptions")}", backend.attempts("subscriptions") <= 40)
        assertTrue("${backend.attempts("unsubscribe")}", backend.attempts("unsubscribe") <= 40)
        report("every secret refused, 1 hour of calls every second")

        backend.devicesAreRefused = false
        openEveryHour(days = 1)
        assertEquals("the opt-out got through", ArselStore.STATUS_REVOKED, store.subscriptionStatus)
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `a device refused right after it registered registers again`() {
        Arsel.setPushToken("fcm-1")
        settle()
        val registration = store.getRequests().single { it.authMode == AuthMode.NONE }
        store.addRequest(
            registration.copy(id = "e", path = "/api/v1/orgs/pub_x/push/engagements", dedupeKey = null, authMode = AuthMode.DEVICE),
        )
        backend.devicesAreRefused = true
        // The one just answered must be out of the store by now, or the next would be taken for it.
        var stillQueued = true
        backend.onCall = { call ->
            if (call.path.endsWith("/engagements")) stillQueued = store.getRequests().any { it.authMode == AuthMode.NONE }
        }
        drain(prefs)
        settle()

        assertEquals(false, stillQueued)
        assertEquals(1, backend.attempts("subscriptions"))
        assertEquals(listOf(AuthMode.DEVICE, AuthMode.NONE), store.getRequests().map { it.authMode })
    }

    @Test
    fun `a logout made offline reaches the server however late`() {
        Arsel.setPushToken("fcm-1")
        run()
        backend.registrationIsDown = true
        Arsel.reset()
        run()
        pass(8 * 24 * 3_600_000L)
        backend.registrationIsDown = false
        Registry.controller.syncDeviceState()
        run()

        assertEquals(store.anonymousId, backend.registrations().last().body.getString("anonymousId"))
        assertEquals(false, store.rebindPending)
    }

    @Test
    fun `a full queue keeps the opt-out`() {
        Arsel.optOut()
        repeat(ArselStore.MAX_QUEUE + 1) { Arsel.track("e$it") }

        assertEquals(ArselStore.MAX_QUEUE, store.getRequests().size)
        assertTrue(store.optedOut)
    }

    private fun deviceCalls() = backend.calls.filter { it.path.contains("/push/") }.map { it.path.substringAfterLast('/') }

    private fun openEveryHour(days: Int) =
        repeat(days * 24) {
            pass(3_600_000)
            Registry.controller.syncDeviceState()
            Arsel.track("hour$it")
            run()
        }

    private fun useEverySecond() {
        repeat(3_600) {
            pass(1_000)
            if (it % 10 == 0) Arsel.setPushToken("fcm-1")
            Arsel.track("second$it")
            run()
        }
        assertEquals(3_600, events("second").size)
        assertEquals(0, wakeUps)
    }

    /** The drains WorkManager would run now: one, and one for every registration that caused. */
    private fun run() {
        settle()
        var left = MAX_DRAINS
        do {
            val registration = store.getRequests().firstOrNull { it.authMode == AuthMode.NONE }?.id
            drains++
            if (drain(prefs) == ListenableWorker.Result.retry()) wakeUps++
            settle()
            val next = store.getRequests().firstOrNull { it.authMode == AuthMode.NONE }?.id
        } while (next != null && next != registration && --left > 0)
    }

    /** Until nothing runs: what ends here may have started something else. */
    private fun settle() =
        runBlocking {
            val job = Registry.scope.coroutineContext[Job]!!
            while (job.children.any()) job.children.toList().joinAll()
        }

    /** Moves the clock on, which here is moving everything the SDK wrote down back. */
    private fun pass(ms: Long) {
        listOf(ArselStore.KEY_RETRY_NOT_BEFORE, ArselStore.KEY_DEVICE_NOT_BEFORE, ArselStore.KEY_RENEWED_AT).forEach {
            prefs.edit().putLong(it, prefs.getLong(it, 0) - ms).commit()
        }
        val aged = store.getRequests().map { it.copy(createdAtMs = it.createdAtMs - ms) }
        prefs.edit().putString(ArselStore.KEY_QUEUE, QueuedRequest.listToJson(aged)).commit()
    }

    private fun events(prefix: String) =
        backend.calls.filter { it.path == ArselStore.EVENTS_PATH && it.body.optString("event").startsWith(prefix) }

    private fun report(what: String) =
        println(
            "BOUND $what: subscriptions ${backend.attempts("subscriptions")}, unsubscribe ${backend.attempts("unsubscribe")}, " +
                "events ${backend.attempts("send")}, drains $drains, wake-ups asked for $wakeUps",
        )

    private companion object {
        const val DAYS_30_HOURS = 30 * 24
        const val MAX_DRAINS = 20
        const val TOKEN_TAKES_MS = 100L
    }
}
