package sa.arsel.core.net

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import sa.arsel.core.Arsel
import sa.arsel.core.Registry
import sa.arsel.core.store.ArselStore

/**
 * Asks Firebase for the push token about once a week, for the phones nobody opens the app on.
 *
 * FCM sometimes drops the registration of a live phone, and the phone only finds out when it asks.
 * Firebase asks Google by itself when the app starts and its token is older than seven days, so an
 * app left unopened stays unreachable. A token that changed is reported as any rotation is.
 *
 * Opens no session, fetches no in-app messages and shows nothing: this is a background start.
 */
internal class TokenRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val bridge = Arsel.fcmBridge
        if (bridge == null) {
            // The app has no Firebase any more. A start with it plans the job again.
            WorkManager.getInstance(applicationContext).cancelUniqueWork(UNIQUE_WORK)
            return Result.success()
        }
        // Not initialized: the host has not started the SDK in this process, so there is nobody to
        // hand a token to. The next start asks anyway.
        if (!Registry.initialized) return Result.success()
        val before = Registry.store.pushToken
        val isInstallationId = refresh(Registry.store, bridge) == true
        // A token the server found dead comes back as another one, which is reported. An installation ID
        // comes back the same, and only a registration makes the server send to it again.
        if (isInstallationId && Registry.store.pushToken == before) Registry.controller.registerAgain().join()
        return Result.success()
    }

    internal companion object {
        const val UNIQUE_WORK = "arsel_token_refresh"

        /**
         * Seven days, which is how old Firebase's stored token must be before it asks Google again,
         * and an hour: at exactly seven the token would be seconds too young, every other time.
         */
        const val INTERVAL_HOURS = 7L * 24 + 1

        private const val ANSWER_TIMEOUT_MS = 60_000L

        /** Emits whenever the push provider hands over a token, changed or not. True for an installation ID. */
        val tokens = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)

        /**
         * Stays until the answer is in: once a worker returns, Android may end the process. What [tokens]
         * said, or null when nothing was asked or nothing came.
         */
        suspend fun refresh(
            store: ArselStore,
            bridge: Arsel.FcmBridge,
        ): Boolean? {
            if (store.optedOut) return null
            return withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
                coroutineScope {
                    val answer = async(start = CoroutineStart.UNDISPATCHED) { tokens.first() }
                    bridge.requestCurrentToken()
                    answer.await()
                }
            }
        }
    }
}
