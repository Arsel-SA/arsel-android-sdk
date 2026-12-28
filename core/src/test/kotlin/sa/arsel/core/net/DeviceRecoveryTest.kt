package sa.arsel.core.net

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.drain
import java.util.UUID

/** A device whose secret is gone or refused has to come back by itself: only a reinstall used to help. */
class DeviceRecoveryTest {
    private val prefs = FakeSharedPreferences()
    private val store = ArselStore(prefs)
    private lateinit var backend: FakeBackend

    @Before
    fun setUp() {
        backend = FakeBackend()
        store.baseUrl = backend.url
        store.clientKey = "pub_x"
    }

    @After
    fun tearDown() = backend.close()

    @Test
    fun `a device without its secret comes back as a new installation and its queue goes out`() {
        val old = store.installationId
        backend.secrets[old] = "lost"
        store.addRequest(engagement())
        store.addRequest(registration())

        drains(2)

        assertNotEquals(old, store.installationId)
        assertEquals("secret-of-${store.installationId}", store.deviceSecret)
        assertTrue(store.getRequests().isEmpty())
        // The old installation moved to this person first, or the server would hand back its last one.
        val (first, second) = backend.registrations()
        assertEquals(old, first.body.getString("installationId"))
        assertEquals(first.body.getString("anonymousId"), second.body.getString("anonymousId"))
        assertEquals(first.body.getString("deviceToken"), second.body.getString("deviceToken"))
    }

    @Test
    fun `a device whose secret is refused gets another one`() {
        backend.secrets[store.installationId] = "another"
        store.deviceSecret = "stale"
        store.addRequest(engagement())
        drains(1)
        assertEquals("kept until there is another", "stale", store.deviceSecret)

        store.addRequest(registration()) // what the refusal schedules in a running app
        drains(2)

        assertEquals("secret-of-${store.installationId}", store.deviceSecret)
        assertTrue(store.getRequests().isEmpty())
    }

    @Test
    fun `a new installation has its person when the weekly check asked for the registration`() {
        backend.secrets[store.installationId] = "lost"
        val weekly = registration()
        store.addRequest(weekly.copy(body = JSONObject(weekly.body).apply { remove("anonymousId") }.toString()))
        drains(1)

        val (first, second) = backend.registrations()
        assertFalse(first.body.has("anonymousId"))
        assertEquals(store.anonymousId, second.body.getString("anonymousId"))
    }

    @Test
    fun `an installation the server deleted keeps its id`() {
        val id = store.installationId
        store.deviceSecret = "stale"
        store.addRequest(engagement())
        drains(1)
        store.addRequest(registration())
        drains(2)

        assertEquals(id, store.installationId)
        assertEquals("secret-of-$id", store.deviceSecret)
        assertEquals(1, backend.registrations().size)
    }

    @Test
    fun `a route the server does not have costs only that request`() {
        val id = store.installationId
        backend.secrets[id] = "good"
        store.deviceSecret = "good"
        store.lastRegisteredHash = "hash"
        store.addRequest(request("/api/v1/orgs/pub_x/new-route", AuthMode.DEVICE))
        store.addRequest(engagement())

        drains(3)

        assertEquals("good", store.deviceSecret)
        assertEquals("hash", store.lastRegisteredHash)
        assertEquals(listOf("/api/v1/orgs/pub_x/new-route"), store.getRequests().map { it.path })
    }

    @Test
    fun `a registration queued before the new installation does not bring the old one back`() {
        backend.secrets[store.installationId] = "lost"
        store.addRequest(registration())
        store.addRequest(registration())

        drains(2)

        assertEquals(store.installationId, backend.registrations().last().body.getString("installationId"))
    }

    @Test
    fun `a server that never gives a secret does not get an installation per drain`() {
        backend.secrets[store.installationId] = "lost"
        store.addRequest(registration())
        drains(1)
        val renewed = store.installationId
        store.secretRefused = true
        store.addRequest(registration())
        drains(1)

        assertEquals(renewed, store.installationId)
    }

    @Test
    fun `a refused registration holds back only what depends on it`() {
        backend.secrets[store.installationId] = "good"
        store.deviceSecret = "good"
        backend.refuseRegistrations()
        store.clearIdentity() // the last person logged out
        store.addRequest(registration())
        store.addRequest(request("/v1/events/send", AuthMode.CLIENT_KEY))
        store.addRequest(engagement())
        store.addRequest(optOut())
        store.addRequest(request("/v1/events/send", AuthMode.CLIENT_KEY))
        store.clientKey = "pub_x"

        drains(1)

        // The server still has the device as the last person's, and the opt-out is the next one's.
        assertEquals(listOf("subscriptions", "subscriptions", "send", "send"), sent())
        assertEquals(listOf("subscriptions", "engagements", "unsubscribe"), store.getRequests().map { it.path.substringAfterLast('/') })

        backend.pushIsOff = false
        store.deviceNotBeforeMs = 0
        drains(1)
        assertEquals(listOf("subscriptions", "engagements", "unsubscribe"), sent().drop(4))
    }

    @Test
    fun `an opt-out made before the logout goes out without the refused registration`() {
        backend.secrets[store.installationId] = "good"
        store.deviceSecret = "good"
        backend.refuseRegistrations()
        store.addRequest(optOut())
        store.clearIdentity()
        store.addRequest(registration())

        drains(1)

        assertEquals(listOf("unsubscribe", "subscriptions", "subscriptions"), sent())
    }

    /** `reset()` queues the registration on another thread, so an opt-out right after it can be first. */
    @Test
    fun `an opt-out made after the logout does not overtake it`() {
        backend.secrets[store.installationId] = "good"
        store.deviceSecret = "good"
        store.clearIdentity()
        store.addRequest(optOut())
        store.addRequest(registration())

        drains(1)

        assertEquals(listOf("subscriptions", "unsubscribe"), sent())
    }

    @Test
    fun `the opt-outs of two people each go out around the logout`() {
        backend.secrets[store.installationId] = "good"
        store.deviceSecret = "good"
        store.addRequest(optOut())
        store.clearIdentity()
        store.addRequest(registration())
        store.addRequest(optOut())
        store.addRequest(optOut())

        drains(1)

        assertEquals(listOf("unsubscribe", "subscriptions", "unsubscribe"), sent())
        assertTrue(store.getRequests().isEmpty())
    }

    /** Without a secret the first one can only go once the device has moved, where the second one counts. */
    @Test
    fun `the opt-outs of two people do not both count for the second`() {
        store.addRequest(optOut())
        store.clearIdentity()
        store.addRequest(registration())
        store.addRequest(optOut())

        drains(1)

        assertEquals(listOf("subscriptions", "unsubscribe"), sent())
        assertTrue(store.getRequests().isEmpty())
    }

    private fun sent() = backend.calls.map { it.path.substringAfterLast('/') }

    @Test
    fun `an opt-out made before the first registration landed goes out after it`() {
        store.addRequest(registration())
        store.addRequest(optOut())

        drains(1)

        assertEquals(listOf("subscriptions", "unsubscribe"), backend.calls.map { it.path.substringAfterLast('/') })
        assertTrue(store.optedOut)
    }

    @Test
    fun `an opt-out does not run out of time`() {
        backend.secrets[store.installationId] = "good"
        store.deviceSecret = "good"
        store.addRequest(optOut().copy(createdAtMs = 0))

        drains(1)

        assertEquals(1, backend.calls.size)
        assertTrue(store.optedOut)
    }

    private fun optOut() =
        request("/api/v1/orgs/pub_x/push/subscriptions/unsubscribe", AuthMode.DEVICE)
            .copy(dedupeKey = ArselStore.DEDUPE_UNSUBSCRIBE, person = store.anonymousId)

    private fun drains(times: Int) =
        repeat(times) {
            store.retryNotBeforeMs = 0
            drain(prefs)
        }

    private fun engagement() = request("/api/v1/orgs/pub_x/push/engagements", AuthMode.DEVICE)

    private fun registration() = request("/api/v1/orgs/pub_x/push/subscriptions", AuthMode.NONE)

    private fun request(
        path: String,
        authMode: AuthMode,
    ) = QueuedRequest(
        id = UUID.randomUUID().toString(),
        path = path,
        body =
            """{"installationId":"${store.installationId}","anonymousId":"${store.anonymousId}","deviceToken":"fcm-1"}""",
        dedupeKey = null,
        authMode = authMode,
        createdAtMs = System.currentTimeMillis(),
    )
}
