package sa.arsel.push.fcm

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.google.android.gms.tasks.OnFailureListener
import com.google.android.gms.tasks.OnSuccessListener
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sa.arsel.core.Arsel
import sa.arsel.core.ArselConfig
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** What Firebase hands over reaches the core, and an app on installation IDs is registered for one. */
class ArselFcmTest {
    private val token = FcmBridgeImpl.fetchToken
    private val register = FcmBridgeImpl.register

    @After
    fun tearDown() {
        FcmBridgeImpl.fetchToken = token
        FcmBridgeImpl.register = register
    }

    @Test
    fun `an app on installation IDs is registered instead`() {
        assertEquals(1, registrationsAfter(IllegalStateException("no tokens here")))
    }

    @Test
    fun `a failure of the network is no reason to register`() {
        assertEquals(0, registrationsAfter(IOException("SERVICE_NOT_AVAILABLE")))
    }

    @Test
    fun `a token and an installation ID both become the push address`() {
        val saved = ConcurrentHashMap<String, Any>()
        // Nothing listens there.
        Arsel.initialize(FakeContext(saved), ArselConfig.Builder("pub_x", "http://127.0.0.1:1").build())
        assertTrue(Arsel.isInitialized())

        assertFalse(isInstallationId { onNewToken("a:token") })
        assertTrue("$saved", saved.containsValue("a:token"))
        assertTrue(isInstallationId { onRegistered("an-installation-id") })
        assertTrue("$saved", saved.containsValue("an-installation-id"))

        FcmBridgeImpl.fetchToken = { Done("b:token", null) }
        FcmBridgeImpl.requestCurrentToken()
        assertTrue("$saved", saved.containsValue("b:token"))
    }

    /** What the core was told the address is. Only the core's own code can see that, hence the reflection. */
    private fun isInstallationId(call: ArselPushService.() -> Unit): Boolean =
        runBlocking {
            val worker = Class.forName("sa.arsel.core.net.TokenRefreshWorker")
            val tokens = worker.getDeclaredField("tokens").apply { isAccessible = true }.get(null) as Flow<*>
            val told = async(start = CoroutineStart.UNDISPATCHED) { tokens.first() }
            ArselPushService().call()
            withTimeout(WAIT_MS) { told.await() } as Boolean
        }

    private fun registrationsAfter(failure: Exception): Int {
        var asked = 0
        FcmBridgeImpl.fetchToken = { Done(null, failure) }
        FcmBridgeImpl.register = {
            asked++
            Done(null, null)
        }
        FcmBridgeImpl.requestCurrentToken()
        return asked
    }

    /** Over already. The real one answers on the main thread, which a JVM test does not have. */
    private class Done<T>(private val value: T?, private val failure: Exception?) : Task<T>() {
        override fun isComplete() = true

        override fun isCanceled() = false

        override fun isSuccessful() = failure == null

        override fun getException() = failure

        override fun getResult(): T = value!!

        override fun <X : Throwable?> getResult(type: Class<X>): T = value!!

        override fun addOnSuccessListener(listener: OnSuccessListener<in T>) = also { if (failure == null) listener.onSuccess(value) }

        override fun addOnSuccessListener(
            executor: Executor,
            listener: OnSuccessListener<in T>,
        ) = addOnSuccessListener(listener)

        override fun addOnSuccessListener(
            activity: Activity,
            listener: OnSuccessListener<in T>,
        ) = addOnSuccessListener(listener)

        override fun addOnFailureListener(listener: OnFailureListener) = also { failure?.let(listener::onFailure) }

        override fun addOnFailureListener(
            executor: Executor,
            listener: OnFailureListener,
        ) = addOnFailureListener(listener)

        override fun addOnFailureListener(
            activity: Activity,
            listener: OnFailureListener,
        ) = addOnFailureListener(listener)
    }

    private class FakeContext(private val saved: MutableMap<String, Any>) : ContextWrapper(null) {
        private val editor: SharedPreferences.Editor =
            proxy(SharedPreferences.Editor::class.java) { name, args ->
                when {
                    name == "remove" -> saved.remove(args[0])
                    name.startsWith("put") -> args[1]?.let { saved[args[0] as String] = it }
                }
                if (name == "commit") true else null
            }
        private val prefs: SharedPreferences =
            proxy(SharedPreferences::class.java) { name, args ->
                when (name) {
                    "edit" -> editor
                    "contains" -> saved.containsKey(args[0])
                    "getAll" -> saved
                    else -> saved[args[0]] ?: args[1]
                }
            }

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(
            name: String?,
            mode: Int,
        ): SharedPreferences = prefs

        @Suppress("UNCHECKED_CAST")
        private fun <T> proxy(
            type: Class<T>,
            answer: (String, Array<out Any?>) -> Any?,
        ): T =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
                val said = answer(method.name, args.orEmpty())
                if (said == null && method.returnType == SharedPreferences.Editor::class.java) self else said
            } as T
    }

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
