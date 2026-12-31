package sa.arsel.core

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.answer
import sa.arsel.core.testing.drain
import sa.arsel.core.testing.settle
import sa.arsel.core.testing.showApp
import sa.arsel.core.testing.startRegistry
import sa.arsel.core.testing.stopRegistry

/** The first start over state an earlier version wrote. */
class IdentityRepairTest {
    private val prefs = FakeSharedPreferences()
    private val store = ArselStore(prefs)
    private val backend = FakeBackend()
    private val oldInstallation = store.installationId
    private val oldAnonymous = store.anonymousId

    @After
    fun tearDown() {
        stopRegistry()
        backend.close()
    }

    @Test
    fun `somebody logged in is registered again under a new anonymous id, then identified`() {
        loggedInBefore()
        store.inAppCatalogue = FakeBackend.bundleOf("for-x")
        store.inAppState = """{"m1":{"shown":2}}"""

        launch()

        assertNotEquals(oldAnonymous, store.anonymousId)
        assertEquals(listOf("Y", "y@example.com", "+966512345678"), listOf(store.externalId, store.identifiedEmail, store.identifiedPhone))
        assertEquals("""{"m1":{"shown":2}}""", store.inAppState)
        assertNull(store.inAppCatalogue)
        assertEquals(listOf("subscriptions", "send"), sent())
        val identify = calls.last().body
        assertEquals("arsel.identify", identify.getString("event"))
        assertEquals("Y", identify.getString("external_id"))
        assertEquals("y@example.com", identify.getString("email"))
        assertEquals(store.anonymousId, identify.getString("anonymous_id"))
        assertEquals(store.anonymousId, backend.registrations().single().body.getString("anonymousId"))
        assertEquals(oldInstallation, store.installationId)
        assertFalse(store.rebindPending)
    }

    @Test
    fun `it happens once`() {
        loggedInBefore()
        launch()
        val repaired = store.anonymousId
        backend.calls.clear()

        launch()

        assertEquals(repaired, store.anonymousId)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `a crash right after the repair loses none of it`() {
        loggedInBefore()
        startRegistry(prefs, backend.url)
        settle()
        stopRegistry()
        val repaired = store.anonymousId
        // Only what the one write held is left.
        val kept = store.getRequests().filter { it.path == ArselStore.EVENTS_PATH }
        prefs.edit().putString(ArselStore.KEY_QUEUE, QueuedRequest.listToJson(kept)).commit()

        launch()

        assertEquals(repaired, store.anonymousId)
        assertEquals(listOf("subscriptions", "send"), sent())
    }

    @Test
    fun `made offline it finishes later`() {
        loggedInBefore()
        backend.registrationIsDown = true
        launch()
        assertTrue(store.rebindPending)

        backend.registrationIsDown = false
        store.retryNotBeforeMs = 0
        launch()

        assertFalse(store.rebindPending)
        assertEquals(1, backend.attempts("send"))
    }

    @Test
    fun `with a lost secret too, the old installation goes first, then the new one, then the identity`() {
        loggedInBefore()
        store.deviceSecret = null

        launch()

        assertEquals(listOf("subscriptions", "subscriptions", "send"), sent())
        assertEquals("Y", calls.last().body.getString("external_id"))
        val (first, second) = backend.registrations().map { it.body }
        assertEquals(oldInstallation, first.getString("installationId"))
        assertEquals(store.installationId, second.getString("installationId"))
        assertNotEquals(oldInstallation, store.installationId)
        assertEquals(setOf(store.anonymousId), calls.map { it.body.optString("anonymousId", store.anonymousId) }.toSet())
    }

    @Test
    fun `with push switched off, the registration from before serves until the new one is in`() {
        loggedInBefore()
        backend.registrationIsRefused = true
        backend.bundle = { FakeBackend.bundleOf("before") }
        launch(onScreen = true)
        assertEquals(FakeBackend.bundleOf("before"), store.inAppCatalogue)
        store.addRequest(store.answer()) // behind the registration that waits
        drain(prefs)
        assertEquals(1, backend.attempts("events"))

        backend.registrationIsRefused = false
        backend.bundle = { FakeBackend.bundleOf("after") }
        store.deviceNotBeforeMs = 1
        launch(onScreen = true)
        assertEquals(FakeBackend.bundleOf("after"), store.inAppCatalogue)
    }

    @Test
    fun `a logout with push switched off does not go on under the last person's registration`() {
        loggedInBefore()
        backend.registrationIsRefused = true
        launch(onScreen = true)
        val fetched = backend.attempts("bundle")

        Arsel.reset()
        settle()
        drain(prefs)
        Registry.inApp.refresh(force = true)
        settle()

        assertEquals(fetched, backend.attempts("bundle"))
        assertNull(store.inAppCatalogue)
    }

    @Test
    fun `an opt-out stays, also one that was still queued`() {
        loggedInBefore()
        store.addRequest(
            QueuedRequest(
                id = "o",
                path = "/api/v1/orgs/pub_x/push/subscriptions/unsubscribe",
                body = JSONObject().put("installationId", oldInstallation).toString(),
                dedupeKey = "unsubscribe",
                authMode = AuthMode.DEVICE,
                createdAtMs = System.currentTimeMillis(),
            ),
        )

        launch()

        assertEquals(1, backend.attempts("unsubscribe"))
        assertEquals("REVOKED", store.subscriptionStatus)
    }

    @Test
    fun `answers from before the update are the same person's and wait for the new secret`() {
        loggedInBefore()
        backend.secrets[oldInstallation] = "another"
        store.markSecret("good", refused = true)
        store.addRequest(store.answer())

        launch()

        assertEquals(1, backend.attempts("events"))
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `nobody logged in is only marked`() {
        store.identifiedEmail = "y@example.com"
        launch()
        assertEquals(oldAnonymous, store.anonymousId)

        // Logging in later is no reason to repair.
        store.externalId = "Y"
        launch()
        assertEquals(oldAnonymous, store.anonymousId)
    }

    @Test
    fun `without a push token it still happens`() {
        store.externalId = "Y"
        launch()

        assertNotEquals(oldAnonymous, store.anonymousId)
        assertEquals("Y", calls.single { it.path == ArselStore.EVENTS_PATH }.body.getString("external_id"))
    }

    /** As an earlier version left it, with the anonymous id still from the person before. */
    private fun loggedInBefore() {
        store.externalId = "Y"
        store.identifiedEmail = "y@example.com"
        store.identifiedPhone = "+966512345678"
        store.installReported = true
        store.pushToken = "fcm-1"
        store.deviceSecret = "good"
        store.lastRegisteredHash = "hash"
        backend.secrets[oldInstallation] = "good"
    }

    /** The app starts, and WorkManager drains. */
    private fun launch(onScreen: Boolean = false) {
        stopRegistry()
        startRegistry(prefs, backend.url)
        if (onScreen) showApp()
        Registry.controller.syncDeviceState()
        settle()
        drain(prefs)
        settle()
    }

    /** The inbox asks for its list in the background, at any moment. */
    private val calls get() = backend.calls.filter { "/app-inbox/" !in it.path }

    private fun sent() = calls.map { it.path.substringAfterLast('/') }
}
