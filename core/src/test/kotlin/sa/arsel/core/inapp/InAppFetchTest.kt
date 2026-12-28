package sa.arsel.core.inapp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import sa.arsel.core.log.ArselLog
import sa.arsel.core.log.LogLevel
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeBackend
import sa.arsel.core.testing.FakeBackend.Companion.bundleOf
import sa.arsel.core.testing.FakeSharedPreferences

/** The catalogue over real HTTP: what arrives. */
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
        const val POLLS = 250
        const val POLL_MS = 20L
    }
}
