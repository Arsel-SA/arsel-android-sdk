package sa.arsel.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.PrefsContext
import sa.arsel.core.testing.startRegistry
import sa.arsel.core.testing.stopRegistry

/** Hosts with their own FirebaseMessagingService show what this does not claim. */
class ArselHandlePushDataTest {
    private val prefs = FakeSharedPreferences()
    private val context = PrefsContext(prefs)

    @Before
    fun setUp() = startRegistry(prefs, "http://127.0.0.1:1")

    @After
    fun tearDown() = stopRegistry()

    @Test
    fun `claims a push without a message and leaves no trace of it`() {
        val push = mapOf("arsel_v" to "1")
        val before = prefs.all

        assertTrue(Arsel.isArselData(push))
        assertTrue(Arsel.handlePushData(context, push))

        // No delivery report, no session, no entry in the list of seen messages.
        assertEquals(before, prefs.all)
    }

    @Test
    fun `leaves a host's own message to the host`() {
        assertFalse(Arsel.handlePushData(context, mapOf("title" to "Host push")))
    }
}
