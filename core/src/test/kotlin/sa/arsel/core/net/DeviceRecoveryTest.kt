package sa.arsel.core.net

import org.junit.After
import org.junit.Assert.assertEquals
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
