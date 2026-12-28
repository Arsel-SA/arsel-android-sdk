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
        store.confirmRebind(store.anonymousId)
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
        store.confirmRebind(store.anonymousId)
        controller.refresh(force = true)
        waitFor("the new person's catalogue") { store.inAppCatalogue != null }
        assertEquals("for-b", shown())
    }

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
        const val SETTLE_MS = 200L
        const val POLLS = 250
        const val POLL_MS = 20L
    }
}
