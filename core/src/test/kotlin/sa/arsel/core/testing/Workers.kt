package sa.arsel.core.testing

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import sa.arsel.core.net.PushSyncWorker
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executor

/** Runs one real drain over [prefs], as WorkManager would once its wait is over. */
internal fun drain(prefs: SharedPreferences): ListenableWorker.Result =
    runBlocking { PushSyncWorker(PrefsContext(prefs), workerParameters()).doWork() }

internal class PrefsContext(private val prefs: SharedPreferences) : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(
        name: String?,
        mode: Int,
    ): SharedPreferences = prefs

    override fun getNoBackupFilesDir(): File = Files.createTempDirectory("arsel").toFile().also { it.deleteOnExit() }
}

/** WorkManager's test artifact needs a device or Robolectric, so the parameters are built by hand. */
internal fun workerParameters(): WorkerParameters {
    val direct = Executor { it.run() }
    val taskExecutor =
        proxy(TaskExecutor::class.java) { method, args ->
            when (method) {
                "getMainThreadExecutor" -> direct
                "executeOnTaskThread" -> (args[0] as Runnable).run()
                else -> null
            }
        }
    val constructor = WorkerParameters::class.java.constructors.first()
    val args =
        constructor.parameterTypes.map { type ->
            when {
                type == UUID::class.java -> UUID.randomUUID()
                type == Int::class.javaPrimitiveType -> 0
                type == TaskExecutor::class.java -> taskExecutor
                type == Executor::class.java -> direct
                java.util.Collection::class.java.isAssignableFrom(type) -> emptyList<String>()
                type.name == "kotlin.coroutines.CoroutineContext" -> Dispatchers.IO
                else -> null
            }
        }
    return constructor.newInstance(*args.toTypedArray()) as WorkerParameters
}

private fun proxy(
    type: Class<*>,
    answer: (String, Array<out Any?>) -> Any?,
): Any =
    Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
        if (method.name == "getSerialTaskExecutor") {
            proxy(method.returnType) { name, inner -> if (name == "execute") (inner[0] as Runnable).run() else false }
        } else {
            answer(method.name, args.orEmpty())
        }
    }
