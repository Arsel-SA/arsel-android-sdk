package sa.arsel.core.inapp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sa.arsel.core.log.ArselLog
import sa.arsel.core.log.LogLevel
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeBackend.Companion.bundleOf
import sa.arsel.core.testing.FakeSharedPreferences
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The catalogue over real HTTP: what arrives, and whose it is. */
class InAppFetchTest {
    private val store = ArselStore(FakeSharedPreferences())
    private lateinit var backend: FakeBackend
    private lateinit var controller: InAppController

    @Before
    fun setUp() {
        backend = FakeBackend()
        store.baseUrl = backend.url
        store.clientKey = "pub_x"
        store.deviceSecret = "secret"
        backend.secrets[store.installationId] = "secret"
        controller = InAppController("pub_x", store, {}, CoroutineScope(Dispatchers.IO), ArselLog(LogLevel.NONE))
    }

    @After
    fun tearDown() = backend.close()

    @Test
    fun `a catalogue over 4096 characters arrives whole`() {
        val long = bundleOf("m1", text = "x".repeat(LONG))
        backend.bundle = { long }

        controller.refresh()

        waitFor("the catalogue") { store.inAppCatalogue != null }
        assertEquals(long, store.inAppCatalogue)
        assertEquals("m1", shown())
    }

    @Test
    fun `logout leaves none of the last person's messages`() {
        store.inAppCatalogue = bundleOf("for-a")
        controller.start(refresh = false)

        logout()

        assertNull(store.inAppCatalogue)
        assertNull(shown())
    }

    @Test
    fun `an answer for the last person that lands after logout is thrown away`() {
        val onTheWire = CountDownLatch(1)
        val answer = CountDownLatch(1)
        backend.bundle = {
            onTheWire.countDown()
            answer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            bundleOf("for-a")
        }
        controller.refresh()
        assertTrue(onTheWire.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        logout()
        store.confirmRegistration(store.anonymousId, hash = null)
        backend.bundle = { bundleOf("for-b") }
        controller.refresh(force = true) // turned away: the first one is still out
        answer.countDown()

        waitFor("the new person's catalogue") { store.inAppCatalogue != null }
        assertEquals("for-b", shown())
    }

    @Test
    fun `nothing is asked for until the server knows about the logout`() {
        backend.bundle = { bundleOf("for-a") }
        logout()

        controller.refresh(force = true)
        Thread.sleep(SETTLE_MS)
        assertTrue(backend.calls.isEmpty())

        backend.bundle = { bundleOf("for-b") }
        store.confirmRegistration(store.anonymousId, hash = null)
        controller.refresh(force = true)
        waitFor("the new person's catalogue") { store.inAppCatalogue != null }
        assertEquals("for-b", shown())
    }

    @Test
    fun `a fetch sits out what is left of the wait for the identity`() {
        store.externalId = "A"
        store.confirmRegistration(store.anonymousId, hash = null)
        store.releaseInApp(System.currentTimeMillis() - ArselStore.IAM_SETTLE_MS + LEFT_MS)
        val asked = System.currentTimeMillis()

        controller.refresh()

        waitFor("the fetch") { backend.calls.isNotEmpty() }
        assertTrue(System.currentTimeMillis() - asked >= LEFT_MS - 50)
    }

    @Test
    fun `a restart does not make the cached messages younger`() {
        val start = System.currentTimeMillis()
        controller.refresh()
        waitFor("the catalogue") { store.inAppCatalogue != null }

        startAt(start + 800_000)
        Thread.sleep(SETTLE_MS)
        assertEquals(1, backend.calls.size)
        startAt(start + 1_000_000)
        waitFor("another fetch") { backend.calls.size == 2 }
    }

    private fun startAt(nowMs: Long) =
        InAppController("pub_x", store, {}, CoroutineScope(Dispatchers.IO), ArselLog(LogLevel.NONE), clock = { nowMs }).start()

    private fun logout() {
        store.clearIdentity()
        controller.clearAudience()
    }

    private fun shown() = controller.pick(System.currentTimeMillis(), "APP_OPEN", null, emptyMap())?.messageId

    private fun waitFor(
        what: String,
        ready: () -> Boolean,
    ) {
        repeat(POLLS) {
            if (ready()) return
            Thread.sleep(POLL_MS)
        }
        throw AssertionError("never happened: $what")
    }

    private companion object {
        const val LONG = 20_000
        const val TIMEOUT_SECONDS = 5L
        const val LEFT_MS = 600L
        const val SETTLE_MS = 200L
        const val POLLS = 250
        const val POLL_MS = 20L
    }
}
