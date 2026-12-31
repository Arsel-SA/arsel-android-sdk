package sa.arsel.core.testing

import android.content.SharedPreferences
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import sa.arsel.core.Arsel
import sa.arsel.core.ArselConfig
import sa.arsel.core.Registry
import sa.arsel.core.log.LogLevel
import sa.arsel.core.model.AuthMode
import sa.arsel.core.model.QueuedRequest
import sa.arsel.core.store.ArselStore
import java.util.UUID

/** Starts the SDK over [prefs], as an app launch does. */
internal fun startRegistry(
    prefs: SharedPreferences,
    url: String,
) = Registry.init(PrefsContext(prefs), ArselConfig.Builder("pub_x", url).logLevel(LogLevel.NONE).build())

/** The registry outlives a test class, and other classes rely on it not being there. */
internal fun stopRegistry() {
    setRegistryFlag("initialized", false)
    Arsel.inbox.engine = null
}

/** The app is on screen, so in-app messages are fetched. */
internal fun showApp() = setRegistryFlag("inAppFetchDeferred", false)

/** Until nothing runs in the background: what ends may have started something else. */
internal fun settle() =
    runBlocking {
        val job = Registry.scope.coroutineContext[Job]!!
        while (job.children.any()) job.children.toList().joinAll()
    }

/** Something somebody did with an in-app message, as it waits in the queue. */
internal fun ArselStore.answer() =
    QueuedRequest(
        id = UUID.randomUUID().toString(),
        path = "/api/v1/orgs/pub_x/in-app/events",
        body = """{"installationId":"$installationId","events":[]}""",
        dedupeKey = null,
        authMode = AuthMode.DEVICE,
        createdAtMs = System.currentTimeMillis(),
    )

private fun setRegistryFlag(
    name: String,
    value: Boolean,
) = Registry::class.java.getDeclaredField(name).apply { isAccessible = true }.setBoolean(Registry, value)
