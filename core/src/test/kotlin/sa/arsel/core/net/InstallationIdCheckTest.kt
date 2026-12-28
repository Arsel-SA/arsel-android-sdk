package sa.arsel.core.net

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import sa.arsel.core.Arsel
import sa.arsel.core.ArselConfig
import sa.arsel.core.Registry
import sa.arsel.core.log.ArselLog
import sa.arsel.core.log.LogLevel
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.DeviceInfo
import sa.arsel.core.store.ArselStore
import sa.arsel.core.testing.FakeSharedPreferences
import sa.arsel.core.testing.PrefsContext
import sa.arsel.core.testing.workerParameters

/** The weekly check on a device the server knows as it is, so only the check itself can cause a registration. */
class InstallationIdCheckTest {
    private val context = PrefsContext(FakeSharedPreferences())

    @Before
    fun setUp() {
        // Nothing listens there.
        Registry.init(context, ArselConfig.Builder("pub_x", "http://127.0.0.1:1").logLevel(LogLevel.NONE).build())
        Registry.state.pushToken = ADDRESS
        Registry.store.deviceSecret = "secret"
        Registry.store.registeredPerson = Registry.store.anonymousId
        Registry.store.lastRegisteredHash = Registry.state.currentDeviceHash(DeviceInfo.collect(context, false))
    }

    @After
    fun tearDown() {
        Registry::class.java.getDeclaredField("initialized").apply { isAccessible = true }.setBoolean(Registry, false)
        Arsel.fcmBridge = null
    }

    @Test
    fun `an installation ID that stayed the same is registered again`() {
        assertEquals(1, registrationsAfterCheck { Arsel.setPushToken(ADDRESS, isInstallationId = true) })
    }

    @Test
    fun `a token that stayed the same is not`() {
        assertEquals(0, registrationsAfterCheck { Arsel.setPushToken(ADDRESS) })
    }

    @Test
    fun `nor is an installation ID after an opt-out`() {
        Registry.store.subscriptionStatus = ArselStore.STATUS_REVOKED
        assertEquals(0, registrationsAfterCheck { Arsel.setPushToken(ADDRESS, isInstallationId = true) })
    }

    @Test
    fun `the check names no person, so the server keeps the contact the device has`() {
        registrationsAfterCheck { Arsel.setPushToken(ADDRESS, isInstallationId = true) }
        assertNull(personInRegistration())
    }

    @Test
    fun `it does when a registration is due anyway`() {
        val due =
            listOf<() -> Unit>(
                { Registry.store.lastRegisteredHash = null },
                { Registry.store.deviceSecret = null },
                { Registry.store.clearIdentity() },
            )
        due.forEach { change ->
            Registry.store.lastRegisteredHash = "known"
            Registry.store.deviceSecret = "secret"
            change()
            registrationsAfterCheck { Arsel.setPushToken(ADDRESS, isInstallationId = true) }
            assertEquals(Registry.store.anonymousId, personInRegistration())
        }
    }

    @Test
    fun `once it went through, the device is still this person's`() {
        registrationsAfterCheck { Arsel.setPushToken(ADDRESS, isInstallationId = true) }
        val check = Registry.store.getRequests().single { it.authMode == AuthMode.NONE }
        PushSyncWorker.applyConfirmed(Registry.store, check, "{}", ArselLog(LogLevel.NONE))
        assertFalse(Registry.state.needsRegistration())
    }

    private fun personInRegistration(): String? {
        val body = JSONObject(Registry.store.getRequests().single { it.authMode == AuthMode.NONE }.body)
        return if (body.has("anonymousId")) body.getString("anonymousId") else null
    }

    private fun registrationsAfterCheck(answer: () -> Unit): Int {
        Arsel.fcmBridge =
            object : Arsel.FcmBridge {
                override fun requestCurrentToken() = answer()
            }
        runBlocking { TokenRefreshWorker(context, workerParameters()).doWork() }
        return Registry.store.getRequests().count { it.authMode == AuthMode.NONE }
    }

    private companion object {
        const val ADDRESS = "address"
    }
}
