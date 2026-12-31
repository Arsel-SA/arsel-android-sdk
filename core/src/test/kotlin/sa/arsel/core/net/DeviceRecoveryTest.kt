package sa.arsel.core.net

import androidx.work.ListenableWorker
import org.json.JSONObject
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
import java.util.UUID

/** A device whose secret is gone or refused comes back by itself, and delays no event meanwhile. */
class DeviceRecoveryTest {
    private val prefs = FakeSharedPreferences()
    private val backend = FakeBackend()
    private val store get() = Registry.store

    @Before
    fun setUp() {
        startRegistry(prefs, backend.url)
        Arsel.setPushToken("fcm-1")
        run()
        backend.calls.clear()
    }

    @After
    fun tearDown() {
        stopRegistry()
        backend.close()
    }

    @Test
    fun `a lost secret makes the device a new installation and its queue goes out`() {
        val old = store.installationId
        store.deviceSecret = null
        store.addRequest(engagement())

        Registry.controller.syncDeviceState()
        run()

        assertNotEquals(old, store.installationId)
        assertEquals("secret-of-${store.installationId}", store.deviceSecret)
        assertTrue(store.getRequests().isEmpty())
        assertEquals(listOf("subscriptions", "subscriptions", "engagements"), sent())
        val (first, second) = backend.registrations().map { it.body }
        assertEquals(old, first.getString("installationId"))
        assertEquals(first.getString("anonymousId"), second.getString("anonymousId"))
        assertEquals(store.installationId, backend.calls.last().body.getString("installationId"))
    }

    @Test
    fun `a refused secret is kept until another one is in hand`() {
        backend.secrets[store.installationId] = "another"
        val stale = store.deviceSecret
        backend.registrationIsDown = true
        store.addRequest(engagement())
        run()
        assertEquals(stale, store.deviceSecret)
        assertTrue(store.secretRefused)

        backend.registrationIsDown = false
        pass(HOUR_MS)
        run()

        assertEquals("secret-of-${store.installationId}", store.deviceSecret)
        assertFalse(store.secretRefused)
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `a new installation has its person when the weekly check asked for the registration`() {
        backend.secrets[store.installationId] = "another"
        Registry.controller.registerAgain()
        settle()
        store.deviceSecret = null
        drain(prefs)

        val (first, second) = backend.registrations().map { it.body }
        assertFalse(first.has("anonymousId"))
        assertEquals(store.anonymousId, second.getString("anonymousId"))
    }

    @Test
    fun `an installation the server deleted keeps its id`() {
        val id = store.installationId
        backend.secrets.clear()
        store.addRequest(engagement())

        run()

        assertEquals(id, store.installationId)
        assertEquals(1, backend.registrations().size)
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `a route the server does not have does not cost the device its secret`() {
        store.addRequest(engagement().copy(path = "/api/v1/orgs/pub_x/new-route"))

        run()

        assertFalse(store.secretRefused)
        assertEquals(0, backend.registrations().size)
    }

    @Test
    fun `a late refusal of the old secret leaves the new one alone`() {
        assertFalse(store.markSecret("the old one", refused = true))
        assertFalse(store.secretRefused)
    }

    @Test
    fun `there is at most one new installation an hour`() {
        val seen = mutableSetOf(store.installationId)
        repeat(90) {
            store.deviceSecret = null
            Registry.controller.registerNow()
            run()
            seen += store.installationId
            pass(60_000)
        }
        // At the start and after an hour.
        assertEquals(3, seen.size)
    }

    @Test
    fun `a new installation whose answer was lost is asked for again before the next person registers`() {
        for (next in listOf({ Arsel.identify(externalId = "B") }, { Arsel.reset() })) {
            val (old, asked) = loseTheNewInstallation()
            backend.losesAnswer = { false }
            backend.calls.clear()

            next()
            run()

            val sent = backend.registrations().map { it.body }
            assertEquals("the same request first", asked.toString(), sent[0].toString())
            assertEquals(asked.getString("installationId"), sent[1].getString("installationId"))
            assertEquals(store.anonymousId, sent[1].getString("anonymousId"))
            assertNotEquals(old, store.installationId)
            assertFalse(store.rebindPending)
        }
    }

    @Test
    fun `a new installation that never reached the server brings its secret when asked for again`() {
        backend.refuses = {
            if (it.body.optString("installationId").let {
                        id ->
                    id.isNotEmpty() && !backend.secrets.containsKey(id)
                }
            ) {
                500
            } else {
                null
            }
        }
        store.deviceSecret = null
        Registry.controller.syncDeviceState()
        run()
        backend.refuses = { null }

        Arsel.reset()
        run()

        assertEquals("secret-of-${store.installationId}", store.usableSecret)
    }

    @Test
    fun `the next registration waits while the repeated request is refused for now`() {
        val (_, asked) = loseTheNewInstallation()
        backend.losesAnswer = { false }
        backend.registrationIsRefused = true
        backend.calls.clear()

        Arsel.reset()
        run()

        assertEquals(listOf(asked.toString()), backend.registrations().map { it.body.toString() })
        assertTrue(store.rebindPending)
    }

    @Test
    fun `a repeated request rejected for good does not block the next registration`() {
        val (old, asked) = loseTheNewInstallation()
        backend.losesAnswer = { false }
        backend.refuses = { if (it.body.optString("installationId") == asked.getString("installationId")) 400 else null }

        Arsel.reset()
        run()

        assertEquals(
            old,
            backend.registrations().last { it.body.getString("anonymousId") == store.anonymousId }.body.getString("installationId"),
        )
        assertNull("forgotten", store.unconfirmedRenewal)
        assertFalse(store.rebindPending)
    }

    /** The installation before, and the request for the new one that the server took without an answer. */
    private fun loseTheNewInstallation(): Pair<String, JSONObject> {
        backend.losesAnswer = { false }
        Arsel.identify(externalId = "A")
        run()
        pass(HOUR_MS)
        val old = store.installationId
        store.deviceSecret = null
        backend.losesAnswer = { it.path.endsWith("/push/subscriptions") && it.body.getString("installationId") != old }
        Registry.controller.syncDeviceState()
        settle()
        drain(prefs)
        assertEquals(old, store.installationId)
        return old to backend.registrations().last().body
    }

    @Test
    fun `an opt-out that cannot be sent does not expire`() {
        val blocked =
            mapOf(
                "refused registration" to {
                    backend.registrationIsRefused = true
                    Arsel.reset()
                },
                "lost secret" to { store.deviceSecret = null },
                "offline" to { backend.refuses = { 500 } },
            )
        for ((why, block) in blocked) {
            block()
            settle()
            Arsel.optOut()
            run()
            pass(8 * 24 * HOUR_MS)
            run()
            assertEquals(why, 1, store.getRequests().count { it.dedupeKey == "unsubscribe" })

            backend.registrationIsRefused = false
            backend.refuses = { null }
            pass(HOUR_MS)
            backend.calls.clear()
            Registry.controller.syncDeviceState()
            run()
            assertEquals(why, 1, backend.attempts("unsubscribe"))
            assertTrue(why, store.installationId in backend.optedOut)
            backend.optedOut.clear()
        }
    }

    @Test
    fun `a full queue drops events, never the opt-out or the registration`() {
        backend.registrationIsDown = true
        Arsel.reset()
        settle()
        Arsel.optOut()
        repeat(ArselStore.MAX_QUEUE + 5) { Arsel.track("e$it") }

        val queue = store.getRequests()
        assertEquals(ArselStore.MAX_QUEUE, queue.size)
        assertEquals(setOf("register", "unsubscribe"), queue.mapNotNull { it.dedupeKey }.toSet())
        assertEquals("e${ArselStore.MAX_QUEUE + 4}", JSONObject(queue.last().body).getString("event"))
    }

    @Test
    fun `after a logout the opt-out is sent again in the same run`() {
        Arsel.optOut()
        run()
        backend.secrets.clear()
        backend.optedOut.clear()

        Arsel.reset()
        settle()
        drain(prefs)

        assertTrue(store.installationId in backend.optedOut)
    }

    @Test
    fun `an opt-out is sent again too when the answer to the registration was lost`() {
        Arsel.optOut()
        run()
        backend.secrets.clear()
        backend.optedOut.clear()
        backend.losesAnswer = { it.path.endsWith("/push/subscriptions") }
        Arsel.setPushToken("fcm-2")
        run()

        backend.losesAnswer = { false }
        pass(2 * HOUR_MS)
        Registry.controller.syncDeviceState()
        run()

        assertTrue(store.installationId in backend.optedOut)
        assertEquals("REVOKED", store.subscriptionStatus)
    }

    @Test
    fun `an opt-out stays in force on a phone the server lost`() {
        Arsel.optOut()
        run()
        backend.secrets.clear()
        backend.optedOut.clear()

        Arsel.setPushToken("fcm-2")
        run()

        assertTrue(store.installationId in backend.optedOut)
        assertEquals("REVOKED", store.subscriptionStatus)
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `an opted-out phone that becomes a new installation stays opted out`() {
        Arsel.optOut()
        run()
        store.deviceSecret = null
        store.subscriptionStatus = null
        val old = store.installationId

        Registry.controller.syncDeviceState()
        run()

        assertNotEquals(old, store.installationId)
        assertEquals("REVOKED", store.subscriptionStatus)
    }

    @Test
    fun `a new installation starts the recovery's hour too`() {
        val now = System.currentTimeMillis()
        assertTrue(store.startRenewal(now))
        assertFalse(store.startRecovery(now + HOUR_MS - 1))
        assertTrue(store.startRecovery(now + HOUR_MS))
    }

    @Test
    fun `registerNow does not sit out the wait of a refused registration`() {
        backend.registrationIsRefused = true
        Arsel.reset()
        run()
        backend.registrationIsRefused = false

        Arsel.registerNow()
        run()

        assertFalse(store.rebindPending)
    }

    @Test
    fun `a refused in-app fetch starts the recovery`() {
        backend.secrets[store.installationId] = "another"

        Registry.inApp.refresh(force = true)
        run()

        assertEquals("secret-of-${store.installationId}", store.deviceSecret)
        assertFalse(store.secretRefused)
    }

    @Test
    fun `an in-app fetch the server takes again ends the refusal`() {
        assertTrue(store.markSecret(store.deviceSecret!!, refused = true))

        Registry.inApp.refresh(force = true)
        settle()

        assertFalse(store.secretRefused)
    }

    @Test
    fun `with everything refused, fetches keep to the hourly cap, the secret and the pace of events`() {
        val secret = store.deviceSecret
        backend.devicesAreRefused = true
        backend.registrationIsRefused = true
        var wakeUps = 0
        repeat(HOURS * 60) {
            Registry.inApp.refresh(force = true)
            settle()
            Arsel.track("minute$it")
            if (drain(prefs) != ListenableWorker.Result.success()) wakeUps++
            assertEquals("minute$it went out at once", it + 1, backend.attempts("send"))
            pass(60_000)
        }

        assertEquals(HOURS, backend.registrations().size)
        assertEquals(secret, store.deviceSecret)
        assertEquals(0, wakeUps)
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `a refused registration holds back only what depends on it`() {
        backend.registrationIsRefused = true
        Arsel.reset()
        settle()
        store.addRequest(engagement())
        repeat(3) {
            Arsel.track("e$it")
            assertEquals(ListenableWorker.Result.success(), drain(prefs))
            assertEquals(it + 1, backend.attempts("send"))
        }
        assertEquals(1, backend.registrations().size)
        assertEquals(0, backend.attempts("engagements"))

        backend.registrationIsRefused = false
        pass(8 * 60_000)
        backend.calls.clear()
        run()

        assertEquals(listOf("subscriptions", "engagements"), sent())
        assertFalse(store.rebindPending)
    }

    @Test
    fun `what waited for a secret goes out in the drain that brings it`() {
        store.deviceSecret = null
        store.addRequest(engagement())
        Registry.controller.syncDeviceState()
        settle()

        drain(prefs)

        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `a logout made offline reaches the server however late`() {
        backend.registrationIsDown = true
        Arsel.reset()
        run()
        pass(8 * 24 * HOUR_MS)
        backend.registrationIsDown = false
        Registry.controller.syncDeviceState()
        run()

        assertEquals(store.anonymousId, backend.registrations().last().body.getString("anonymousId"))
        assertFalse(store.rebindPending)
    }

    @Test
    fun `a logout does not sit out the wait of an earlier registration`() {
        backend.registrationIsRefused = true
        Arsel.reset()
        run()
        backend.registrationIsRefused = false
        Arsel.reset()
        run()

        assertFalse(store.rebindPending)
    }

    @Test
    fun `an opt-out made before the logout goes out without the refused registration`() {
        backend.registrationIsRefused = true
        store.addRequest(optOut())
        Arsel.reset()
        settle()

        drain(prefs)

        assertEquals(listOf("unsubscribe", "subscriptions"), sent())
    }

    @Test
    fun `an opt-out does not wait for a refused registration of the same person`() {
        backend.registrationIsRefused = true
        store.lastRegisteredHash = null
        Registry.controller.registerNow()
        settle()
        store.addRequest(optOut())

        drain(prefs)

        assertEquals(listOf("subscriptions", "unsubscribe"), sent())
    }

    /** `reset()` queues the registration on another thread, so an opt-out right after it can be first. */
    @Test
    fun `an opt-out made after the logout does not overtake it`() {
        for (refused in listOf(false, true)) {
            backend.registrationIsRefused = refused
            backend.calls.clear()
            store.clearIdentity()
            store.addRequest(optOut())
            Registry.controller.syncDeviceState()
            settle()

            drain(prefs)

            assertEquals(if (refused) listOf("subscriptions") else listOf("subscriptions", "unsubscribe"), sent())
        }
    }

    @Test
    fun `an opt-out during the one-time repair does not wait for a refused registration`() {
        store.externalId = "A"
        prefs.edit().remove(ArselStore.KEY_IDENTITY_REPAIRED).commit()
        assertTrue(store.repairIdentity())
        backend.registrationIsRefused = true
        Registry.controller.syncDeviceState()
        settle()
        store.addRequest(optOut())

        drain(prefs)

        assertEquals(1, backend.attempts("unsubscribe"))
    }

    @Test
    fun `the opt-outs of two people each go out around the logout`() {
        store.addRequest(optOut())
        Arsel.reset()
        settle()
        store.addRequest(optOut())
        store.addRequest(optOut())

        drain(prefs)

        assertEquals(listOf("unsubscribe", "subscriptions", "unsubscribe"), sent())
        assertTrue(store.getRequests().isEmpty())
    }

    /** Without a secret the first one can only go once the device has moved, where the second one counts. */
    @Test
    fun `the opt-outs of two people do not both count for the second`() {
        store.deviceSecret = null
        store.addRequest(optOut())
        Arsel.reset()
        settle()
        store.addRequest(optOut())

        drain(prefs)

        assertEquals(listOf("subscriptions", "subscriptions", "unsubscribe"), sent())
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `events go past a repeated request that is refused for now`() {
        for (code in listOf(429, 503)) {
            val (_, asked) = loseTheNewInstallation()
            backend.losesAnswer = { false }
            backend.refuses = { if (it.path.endsWith("/push/subscriptions")) code else null }
            Arsel.reset()
            settle()
            store.addRequest(engagement())
            Arsel.track("after")
            backend.calls.clear()

            assertEquals("asked again later", ListenableWorker.Result.retry(), drain(prefs))

            assertEquals(listOf("subscriptions", "send"), sent())
            assertEquals(asked.toString(), backend.registrations().single().body.toString())
            backend.refuses = { null }
            pass(HOUR_MS)
            run()
            assertFalse(store.rebindPending)
        }
    }

    @Test
    fun `events go past an opt-out that is refused for now, the next person's registration does not`() {
        for (code in listOf(429, 503)) {
            backend.refuses = { if (it.path.endsWith("/unsubscribe")) code else null }
            store.addRequest(optOut())
            Arsel.reset()
            settle()
            Arsel.track("after")
            backend.calls.clear()

            assertEquals("asked again later", ListenableWorker.Result.retry(), drain(prefs))
            assertEquals(listOf("unsubscribe", "send"), sent())

            backend.refuses = { null }
            pass(HOUR_MS)
            backend.calls.clear()
            drain(prefs)
            assertEquals(listOf("unsubscribe", "subscriptions"), sent())
        }
    }

    @Test
    fun `the longest wait the server asked for counts`() {
        backend.refuses = { if (it.path.endsWith("/unsubscribe")) 429 else 503 }
        backend.retryAfterSeconds = { if (it.path.endsWith("/unsubscribe")) 3600 else 1 }
        store.addRequest(optOut())
        Arsel.track("after")

        val before = System.currentTimeMillis()
        drain(prefs)

        assertEquals(listOf("unsubscribe", "send"), sent())
        assertTrue(store.retryNotBeforeMs >= before + HOUR_MS)
    }

    private fun sent() = backend.calls.map { it.path.substringAfterLast('/') }

    /** The drains WorkManager would run now. */
    private fun run() =
        repeat(3) {
            settle()
            drain(prefs)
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

    private fun optOut() =
        engagement().copy(
            path = "/api/v1/orgs/pub_x/push/subscriptions/unsubscribe",
            dedupeKey = QueuedRequest.DEDUPE_UNSUBSCRIBE,
            person = store.anonymousId,
        )

    private fun engagement() =
        QueuedRequest(
            id = UUID.randomUUID().toString(),
            path = "/api/v1/orgs/pub_x/push/engagements",
            body = """{"installationId":"${store.installationId}","events":[]}""",
            dedupeKey = null,
            authMode = AuthMode.DEVICE,
            createdAtMs = System.currentTimeMillis(),
        )

    private companion object {
        const val HOURS = 3
        const val HOUR_MS = 60L * 60 * 1000
    }
}
