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
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.net.RequestQueue
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.FakeWorkManager
import sa.arsel.core.testing.answer
import sa.arsel.core.testing.drain
import sa.arsel.core.testing.settle
import sa.arsel.core.testing.showApp
import sa.arsel.core.testing.startRegistry
import sa.arsel.core.testing.stopRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Logout and a change of person through the public functions. */
class ArselIdentityTest {
    private val prefs = FakeSharedPreferences()
    private val backend = FakeBackend()
    private val store get() = Registry.store

    @Before
    fun setUp() = startRegistry(prefs, backend.url)

    @After
    fun tearDown() {
        stopRegistry()
        backend.close()
    }

    @Test
    fun `the first login keeps the anonymous id`() {
        val before = store.anonymousId
        Arsel.identify(externalId = "A")
        Arsel.identify(externalId = "A", email = "a@example.com")

        assertEquals(before, store.anonymousId)
        assertFalse(store.rebindPending)
    }

    @Test
    fun `identify as somebody else is a logout first`() {
        Arsel.identify(externalId = "A", email = "a@example.com")
        val anonymousOfA = store.anonymousId
        store.inAppCatalogue = FakeBackend.bundleOf("for-a")

        Arsel.identify(externalId = "B")

        assertNotEquals(anonymousOfA, store.anonymousId)
        assertTrue(store.rebindPending)
        assertNull(store.identifiedEmail)
        assertNull(store.inAppCatalogue)
        assertEquals("B", store.externalId)
    }

    @Test
    fun `a change of person made offline reaches the server later, the registration first`() {
        Arsel.setPushToken("fcm-1")
        Arsel.identify(externalId = "A")
        settle()
        drain(prefs)
        backend.calls.clear()

        Arsel.identify(externalId = "B")
        settle()
        val anonymousOfB = store.anonymousId
        // The process dies before the network is back.
        stopRegistry()
        drain(prefs)

        assertEquals(listOf("subscriptions", "send"), calls.map { it.path.substringAfterLast('/') })
        assertEquals("B", calls.last().body.getString("external_id"))
        assertEquals(anonymousOfB, backend.registrations().single().body.getString("anonymousId"))
        assertFalse(store.rebindPending)
    }

    @Test
    fun `a registration from before the change of person does not count for the next one`() {
        Arsel.setPushToken("fcm-1")
        settle()
        val late = store.getRequests().single { it.dedupeKey == "register" }
        Arsel.reset()
        settle()
        prefs.edit().remove("request_queue").commit()
        store.addRequest(late)
        drain(prefs)
        assertTrue(store.rebindPending)

        Registry.controller.syncDeviceState()
        settle()
        drain(prefs)

        assertEquals(store.anonymousId, backend.registrations().last().body.getString("anonymousId"))
        assertFalse(store.rebindPending)
    }

    @Test
    fun `a crash during a change of person never leaves nobody logged in`() {
        Arsel.identify(externalId = "A", email = "a@example.com")
        val seen = mutableSetOf<List<String?>>()
        prefs.onWrite = { seen += listOf(store.externalId, store.identifiedEmail) }

        Arsel.identify(externalId = "B", email = "b@example.com")

        assertEquals(setOf(listOf("B", "b@example.com")), seen.filter { it.first() != "A" }.toSet())
    }

    @Test
    fun `every registration is followed by the identity, however somebody logged in`() {
        Arsel.setPushToken("fcm-1")
        val logins =
            listOf(
                "email" to { Arsel.identify(email = "a@example.com") },
                "phone_number" to { Arsel.identify(phoneNumber = "+966512345678") },
                "external_id" to { Arsel.identify(externalId = "A") },
            )
        for ((field, login) in logins) {
            Arsel.reset()
            login()
            settle()
            drain(prefs)
            backend.calls.clear()

            Registry.controller.registerNow()
            settle()
            drain(prefs)

            assertEquals(field, listOf("subscriptions", "send"), sent())
            assertTrue(field, calls.last().body.has(field))
        }
    }

    @Test
    fun `a crash right after a registration does not lose the identity that has to follow`() {
        Arsel.setPushToken("fcm-1")
        Arsel.identify(externalId = "A")
        settle()
        drain(prefs)
        prefs.edit().remove(ArselStore.KEY_IAM_NOT_BEFORE).commit()
        Registry.controller.registerNow()
        settle()
        val queued = mutableListOf<Boolean>()
        prefs.onWrite = { if (store.inAppNotBeforeMs == ArselStore.IAM_HELD) queued += store.isPersonQueued() }

        drain(prefs)

        assertTrue(queued.first())
    }

    @Test
    fun `an event of the person behind the registration makes another identify needless`() {
        Arsel.setPushToken("fcm-1")
        Arsel.identify(externalId = "A")
        settle()
        drain(prefs)
        backend.calls.clear()

        Arsel.track("after")
        Registry.controller.registerNow()
        settle()
        drain(prefs)

        assertEquals(listOf("subscriptions", "send"), sent())
        assertEquals("after", calls.last().body.getString("event"))
    }

    @Test
    fun `an identify is sent though push is off or there is no token`() {
        Arsel.identify(externalId = "A")
        drain(prefs)
        assertEquals("arsel.identify", calls.last().body.getString("event"))

        backend.registrationIsRefused = true
        Arsel.setPushToken("fcm-1")
        Arsel.identify(externalId = "B")
        settle()
        drain(prefs)
        assertEquals("B", calls.last().body.getString("external_id"))
    }

    @Test
    fun `in-app messages wait until the identity after a registration was sent, also over a restart`() {
        showApp()
        drain(prefs) // the install
        Arsel.setPushToken("fcm-1")
        backend.eventsAreDown = true
        Arsel.identify(externalId = "A")
        settle()
        drain(prefs)
        launchAgain()
        assertEquals(ArselStore.IAM_HELD, store.inAppNotBeforeMs)
        assertEquals(0, backend.attempts("bundle"))

        backend.eventsAreDown = false
        store.retryNotBeforeMs = 0
        prefs.onWrite = { if (store.inAppNotBeforeMs in 1 until ArselStore.IAM_HELD) released += store.inAppNotBeforeMs }
        val before = System.currentTimeMillis()
        drain(prefs)
        assertTrue(released.first() >= before + ArselStore.IAM_SETTLE_MS)
        assertEquals("not at once", 0, backend.attempts("bundle"))

        settle()
        assertEquals(1, backend.attempts("bundle"))
    }

    @Test
    fun `in-app messages do not wait for an identity that was dropped`() {
        drain(prefs) // the install
        Arsel.setPushToken("fcm-1")
        backend.eventsAreDown = true
        Arsel.identify(externalId = "A")
        settle()
        drain(prefs)
        assertEquals(ArselStore.IAM_HELD, store.inAppNotBeforeMs)

        store.clientKey = ""
        store.retryNotBeforeMs = 0
        drain(prefs)
        assertTrue(store.inAppNotBeforeMs < ArselStore.IAM_HELD)
    }

    @Test
    fun `somebody who comes back gets their messages, not the ones for nobody`() {
        backend.bundle = {
            val last = calls.last { it.path.endsWith("/push/subscriptions") || it.body.has("external_id") }
            FakeBackend.bundleOf("for-${last.body.optString("external_id").ifEmpty { "nobody" }}")
        }
        Arsel.setPushToken("fcm-1")
        settle()
        drain(prefs)
        launchAgain()
        assertEquals(FakeBackend.bundleOf("for-nobody"), store.inAppCatalogue)

        for (login in listOf({ Arsel.identify(externalId = "A") }, { Arsel.identify(email = "a@example.com") })) {
            login()
            launchAgain()
            assertEquals("not before the server knows", FakeBackend.bundleOf("for-nobody"), store.inAppCatalogue)
            drain(prefs)
            // The five seconds are over, and the app was closed meanwhile.
            Thread.sleep(2)
            prefs.edit().putLong(ArselStore.KEY_IAM_NOT_BEFORE, System.currentTimeMillis()).commit()
            launchAgain(force = false)
            assertEquals(FakeBackend.bundleOf("for-A"), store.inAppCatalogue)
            store.inAppCatalogue = FakeBackend.bundleOf("for-nobody")
        }
    }

    @Test
    fun `an app killed before the identity was queued sends it on the next start`() {
        showApp()
        Arsel.setPushToken("fcm-1")
        settle()
        drain(prefs)
        backend.calls.clear()
        store.addIdentity("A", null, null)
        assertTrue(store.getRequests().isEmpty())

        stopRegistry()
        val work = FakeWorkManager.install()
        startRegistry(prefs, backend.url)
        settle()
        FakeWorkManager.remove()
        assertTrue(RequestQueue.UNIQUE_WORK in work.scheduled)
        drain(prefs)

        assertEquals("A", calls.single { it.path == ArselStore.EVENTS_PATH }.body.getString("external_id"))
        assertTrue(store.inAppNotBeforeMs < ArselStore.IAM_HELD)
    }

    @Test
    fun `naming the same person again does not hold their messages back`() {
        Arsel.identify(externalId = "A")
        drain(prefs)
        prefs.edit().remove(ArselStore.KEY_IAM_NOT_BEFORE).commit()

        Arsel.identify(externalId = "A")

        assertEquals(0L, store.inAppNotBeforeMs)
    }

    @Test
    fun `an identity whose event was dropped is queued again, once`() {
        Arsel.setPushToken("fcm-1")
        for ((why, code) in listOf("refused once" to 1, "always refused" to Int.MAX_VALUE)) {
            Arsel.reset()
            Arsel.identify(externalId = "A")
            settle()
            drain(prefs)
            var left = code
            backend.refuses = { if (it.path == ArselStore.EVENTS_PATH && left-- > 0) 400 else null }
            backend.calls.clear()
            Registry.controller.registerNow()
            settle()
            Arsel.track("refused")
            repeat(3) { drain(prefs) }

            assertEquals(why, listOf("refused", "arsel.identify"), calls.mapNotNull { it.body.optString("event").ifEmpty { null } })
            assertTrue(why, store.inAppNotBeforeMs < ArselStore.IAM_HELD)
            backend.refuses = { null }
        }
    }

    @Test
    fun `an expired event does not count for the identity that has to follow a registration`() {
        Arsel.setPushToken("fcm-1")
        Arsel.identify(externalId = "A")
        settle()
        // As the one that was queued again, which is not asked for once more when it is dropped.
        val old = { it: QueuedRequest -> it.copy(createdAtMs = 1, dedupeKey = ArselStore.DEDUPE_IDENTIFY) }
        val aged = store.getRequests().map { if (it.path == ArselStore.EVENTS_PATH) old(it) else it }
        prefs.edit().putString(ArselStore.KEY_QUEUE, QueuedRequest.listToJson(aged)).commit()

        drain(prefs)

        assertEquals("A", calls.last().body.getString("external_id"))
    }

    @Test
    fun `answers of the last person never go out under the next one's registration`() {
        Arsel.setPushToken("fcm-1")
        Arsel.identify(externalId = "A")
        settle()
        drain(prefs)
        for (refusalIsKnown in listOf(true, false)) {
            backend.secrets[store.installationId] = "another"
            if (refusalIsKnown) store.markSecret(store.deviceSecret!!, refused = true)
            backend.calls.clear()
            store.addRequest(store.answer())

            Arsel.identify(externalId = "next $refusalIsKnown")
            repeat(3) {
                settle()
                drain(prefs)
            }

            assertEquals(if (refusalIsKnown) 0 else 1, backend.attempts("events"))
            assertTrue(store.getRequests().isEmpty())
            prefs.edit().remove(ArselStore.KEY_RENEWED_AT).remove(ArselStore.KEY_RECOVERY_AT).commit()
        }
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
            letGo.await(10, TimeUnit.SECONDS)
        }
        val slow = thread { drain(prefs) }
        assertTrue(onTheWire.await(10, TimeUnit.SECONDS))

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

    /** Killed after the next person registered, the app would send what is still there under their registration. */
    @Test
    fun `nothing the last person's device sent is left on disk when the next one registers`() {
        Arsel.setPushToken("fcm-1")
        settle()
        drain(prefs)
        for (hasSecret in listOf(true, false)) {
            if (!hasSecret) store.deviceSecret = null
            store.addRequest(store.answer())
            if (hasSecret) store.addRequest(store.answer().copy(dedupeKey = QueuedRequest.DEDUPE_UNSUBSCRIBE))
            Arsel.reset()
            settle()
            var left: List<AuthMode>? = null
            backend.refuses = {
                if (it.path.endsWith("/push/subscriptions")) left = left ?: store.getRequests().map { req -> req.authMode }
                null
            }

            drain(prefs)

            assertEquals("has a secret: $hasSecret", listOf(AuthMode.NONE), left)
            backend.refuses = { null }
        }
    }

    @Test
    fun `diagnostics do not count a refused secret`() {
        Arsel.setPushToken("fcm-1")
        settle()
        drain(prefs)
        assertTrue(diagnostics().hasDeviceSecret && diagnostics().isRegistered)

        store.markSecret(store.deviceSecret!!, refused = true)

        assertFalse(diagnostics().hasDeviceSecret)
        assertFalse(diagnostics().isRegistered)
    }

    private val released = mutableListOf<Long>()

    private fun diagnostics() = Arsel.diagnostics()!!

    /** The inbox asks for its list in the background, at any moment. */
    private val calls get() = backend.calls.filter { "/app-inbox/" !in it.path }

    private fun sent() = calls.map { it.path.substringAfterLast('/') }

    private fun launchAgain(force: Boolean = true) {
        stopRegistry()
        startRegistry(prefs, backend.url)
        showApp()
        Registry.inApp.refresh(force)
        settle()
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

        val events = store.getRequests().map { JSONObject(it.body) }.filter { it.has("event") }.associateBy { it.getString("event") }
        assertEquals("A", events.getValue("of a").getString("external_id"))
        assertEquals("B", events.getValue("of b").getString("external_id"))
        assertFalse(events.getValue("of nobody").has("external_id"))
        assertEquals(3, listOf("of a", "of b", "of nobody").map { events.getValue(it).getString("anonymous_id") }.toSet().size)
    }

    @Test
    fun `a confirmed logout fetches in-app messages by itself, but only with the app on screen`() {
        backend.bundle = { FakeBackend.bundleOf("for-b") }
        Arsel.setPushToken("fcm-1")
        Arsel.reset()
        settle()
        drain(prefs)
        settle()
        assertNull(store.inAppCatalogue)

        showApp()
        Arsel.reset()
        settle()
        drain(prefs)
        settle()
        assertEquals(FakeBackend.bundleOf("for-b"), store.inAppCatalogue)
    }
}
