package sa.arsel.core.testing

import android.annotation.SuppressLint
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.impl.WorkManagerImpl
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A stand-in for WorkManager with a network that is always there: work under a name that is in use is
 * dropped with KEEP, and runs after its own delay and [LATENCY_MS]. Only names in [workers] run at all.
 */
@SuppressLint("RestrictedApi")
internal class FakeWorkManager private constructor() : WorkManagerImpl(null!!, null!!, null!!, null!!, null!!, null!!, null!!) {
    // Set by [install]: the instance is made without its constructor, which needs a device.
    private lateinit var busy: MutableSet<String>
    private lateinit var workers: Map<String, () -> CoroutineWorker>
    lateinit var scheduled: MutableList<String>

    override fun enqueueUniqueWork(
        name: String,
        policy: ExistingWorkPolicy,
        work: List<OneTimeWorkRequest>,
    ): Operation {
        scheduled += name
        val worker = workers[name]
        if (worker != null && busy.add(name)) {
            thread(isDaemon = true) {
                Thread.sleep(work.single().workSpec.initialDelay + LATENCY_MS)
                runCatching { runBlocking { worker().doWork() } }
                busy -= name
            }
        }
        return operation()
    }

    override fun enqueueUniquePeriodicWork(
        name: String,
        policy: ExistingPeriodicWorkPolicy,
        work: PeriodicWorkRequest,
    ): Operation {
        check(policy == ExistingPeriodicWorkPolicy.KEEP)
        scheduled += name
        return operation()
    }

    override fun cancelUniqueWork(name: String): Operation {
        scheduled -= name
        return operation()
    }

    private fun operation() =
        java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Operation::class.java)) { _, _, _ -> null } as Operation

    companion object {
        private const val LATENCY_MS = 30L

        fun install(workers: Map<String, () -> CoroutineWorker> = emptyMap()): FakeWorkManager {
            val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val made = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, FakeWorkManager::class.java)
            return (made as FakeWorkManager).also {
                it.busy = ConcurrentHashMap.newKeySet()
                it.workers = workers
                it.scheduled = CopyOnWriteArrayList()
                WorkManagerImpl.setDelegate(it)
            }
        }

        fun remove() = WorkManagerImpl.setDelegate(null)
    }
}
