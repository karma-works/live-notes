package works.karma.livenotes.companion.queue

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/** Schedules [SendWorker] as one unique chain, so items are never sent twice in parallel. */
object SendQueue {
    private const val NAME = "send-queue"

    private fun request(delaySeconds: Long) = OneTimeWorkRequestBuilder<SendWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
        .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
        .build()

    /**
     * Run now: on app start, a new item, re-pairing, or when the network returns. A running worker
     * is never cancelled (it may be in the middle of an upload); the new run is appended instead.
     * A run waiting for backoff or a poll delay is replaced, so it starts right away.
     * Blocking; call off the main thread.
     */
    fun kick(context: Context) {
        val wm = WorkManager.getInstance(context)
        val running = wm.getWorkInfosForUniqueWork(NAME).get().any { it.state == WorkInfo.State.RUNNING }
        wm.enqueueUniqueWork(NAME, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, request(0))
    }

    /** Called by the worker itself: run again after [delaySeconds] to poll processing items. */
    fun schedulePoll(context: Context, delaySeconds: Long) {
        WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request(delaySeconds))
    }
}
