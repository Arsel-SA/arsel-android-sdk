package sa.arsel.core.net

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sa.arsel.core.Arsel
import sa.arsel.core.ArselConfig
import sa.arsel.core.Registry
import sa.arsel.core.log.ArselLog
import sa.arsel.core.log.LogLevel
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.FakeWorkManager
import sa.arsel.core.testing.PrefsContext
import sa.arsel.core.testing.settle
import sa.arsel.core.testing.startRegistry
import sa.arsel.core.testing.stopRegistry
import sa.arsel.core.testing.workerParameters

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TokenRefreshWorkerTest {
    private val store = ArselStore(FakeSharedPreferences())
    private var asked = 0
    private val bridge =
        object : Arsel.FcmBridge {
            override fun requestCurrentToken() {
                asked += 1
            }
        }

    @Test
    fun `stays until Firebase has answered`() =
        runTest {
            val work = launch { TokenRefreshWorker.refresh(store, bridge) }
            runCurrent()
            assertEquals(1, asked)
            assertFalse(work.isCompleted)

            TokenRefreshWorker.tokens.emit(false)
            runCurrent()

            assertTrue(work.isCompleted)
            assertEquals(0L, testScheduler.currentTime)
        }

    @Test
    fun `gives up when Firebase never answers`() =
        runTest {
            val work = launch { TokenRefreshWorker.refresh(store, bridge) }
            advanceUntilIdle()

            assertTrue(work.isCompleted)
        }

    @Test
    fun `asks for nothing once the user opted out, sent or not`() =
        runTest {
            val optOut =
                QueuedRequest(
                    id = "r1",
                    path = "/api/v1/orgs/pub_x/push/subscriptions/unsubscribe",
                    body = "{}",
                    dedupeKey = QueuedRequest.DEDUPE_UNSUBSCRIBE,
                    authMode = AuthMode.DEVICE,
                    createdAtMs = 0L,
                )
            store.addRequest(optOut)
            TokenRefreshWorker.refresh(store, bridge)

            PushSyncWorker.applyConfirmed(store, optOut, "{}", ArselLog(LogLevel.NONE))
            store.removeRequests(setOf(optOut.id))
            TokenRefreshWorker.refresh(store, bridge)

            assertEquals(0, asked)
        }

    @Test
    fun `an opt-out ends the job, and the next start does not bring it back`() {
        val work = FakeWorkManager.install()
        try {
            Arsel.fcmBridge = bridge
            startRegistry(FakeSharedPreferences(), "http://127.0.0.1:1")
            Registry.controller.keepTokenFresh()
            settle()
            assertTrue(TokenRefreshWorker.UNIQUE_WORK in work.scheduled)

            Arsel.optOut()
            assertFalse(TokenRefreshWorker.UNIQUE_WORK in work.scheduled)
            Registry.controller.keepTokenFresh()
            settle()
            assertFalse(TokenRefreshWorker.UNIQUE_WORK in work.scheduled)
        } finally {
            Arsel.fcmBridge = null
            FakeWorkManager.remove()
            stopRegistry()
        }
    }

    /** A second process of the app has no Firebase either, and must not end the job of the first. */
    @Test
    fun `a start plans the refresh, and only the job itself ends it once Firebase is gone`() {
        val work = FakeWorkManager.install()
        try {
            for (firebase in listOf(bridge, null)) {
                Arsel.fcmBridge = firebase
                Arsel.initialize(PrefsContext(FakeSharedPreferences()), ArselConfig.Builder("pub_x", "http://127.0.0.1:1").build())
                settle()
                stopRegistry()
                assertTrue(TokenRefreshWorker.UNIQUE_WORK in work.scheduled)
            }

            runBlocking { TokenRefreshWorker(PrefsContext(FakeSharedPreferences()), workerParameters()).doWork() }
            assertFalse(TokenRefreshWorker.UNIQUE_WORK in work.scheduled)
        } finally {
            Arsel.fcmBridge = null
            stopRegistry()
            FakeWorkManager.remove()
        }
    }

    @Test
    fun `a start without Firebase plans nothing`() {
        val work = FakeWorkManager.install()
        try {
            startRegistry(FakeSharedPreferences(), "http://127.0.0.1:1")
            Registry.controller.keepTokenFresh()
            settle()
            assertFalse(TokenRefreshWorker.UNIQUE_WORK in work.scheduled)
        } finally {
            FakeWorkManager.remove()
            stopRegistry()
        }
    }
}
