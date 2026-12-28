package sa.arsel.core.net

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import sa.arsel.core.Arsel

/**
 * Sends what the user did in the inbox once there is a network, whether or not the app is still open.
 * Apart from [PushSyncWorker], so that neither waits for the other.
 */
internal class InboxWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result =
        when {
            Arsel.inbox.engine?.sendUnsent() ?: true -> Result.success()
            runAttemptCount < MAX_ATTEMPTS -> Result.retry()
            // Still saved. The next app open sends it.
            else -> Result.failure()
        }

    internal companion object {
        const val UNIQUE_WORK = "arsel_inbox_sync"
        private const val MAX_ATTEMPTS = 8
    }
}
