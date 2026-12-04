package works.karma.livenotes.companion.queue

import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import works.karma.livenotes.companion.Graph
import works.karma.livenotes.companion.Notifications
import works.karma.livenotes.companion.R
import works.karma.livenotes.companion.api.ApiClient

/**
 * Sends waiting items and polls items the server is working on. Retries with exponential
 * backoff while the server is unreachable; schedules itself again while items are processing.
 */
class SendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val pairing = Graph.pairing.pairing.value ?: return Result.success() // sent after pairing
        val store = Graph.queue
        val processor = QueueProcessor(store, ApiClient(pairing.baseUrl, pairing.token))
        var retry = false
        val handled = HashSet<String>()
        // Repeat while new items arrive during the run (e.g. a share while a long upload runs).
        repeat(MAX_PASSES) {
            val todo = store.list().filter {
                (it.state == ItemState.WAITING || it.state == ItemState.PROCESSING) && it.id !in handled
            }
            if (todo.isEmpty()) return@repeat
            for (item in todo) {
                handled += item.id
                if (item.kind == ItemKind.AUDIO && item.state == ItemState.WAITING) promoteToForeground(item)
                val outcome = processor.process(item)
                Log.i(TAG, "item ${item.id} ${item.state} -> $outcome")
                if (outcome == QueueProcessor.Outcome.RETRY) retry = true
            }
        }
        if (retry) return Result.retry()
        val processing = store.list().filter { it.state == ItemState.PROCESSING }
        if (processing.isNotEmpty()) {
            val newest = processing.maxOf { it.sentAt ?: 0L }
            SendQueue.schedulePoll(applicationContext, pollDelaySeconds(System.currentTimeMillis() - newest))
        }
        return Result.success()
    }

    /** Long uploads may exceed WorkManager's 10-minute limit; a foreground worker may not. */
    private suspend fun promoteToForeground(item: QueueItem) {
        val size = Graph.queue.audioFile(item)?.length() ?: 0L
        if (size < FOREGROUND_BYTES) return
        val notification = NotificationCompat.Builder(applicationContext, Notifications.CHANNEL_UPLOAD)
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle(applicationContext.getString(R.string.upload_notification))
            .setOngoing(true)
            .setSilent(true)
            .build()
        try {
            setForeground(ForegroundInfo(Notifications.ID_UPLOAD, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
        } catch (e: IllegalStateException) {
            // Not allowed from the background on Android 12+; the upload still runs normally.
            Log.w(TAG, "foreground upload not allowed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SendWorker"
        private const val MAX_PASSES = 5
        private const val FOREGROUND_BYTES = 8L * 1024 * 1024

        /** Poll often right after sending (short items finish fast), then calm down. */
        fun pollDelaySeconds(sinceSentMillis: Long): Long = when {
            sinceSentMillis < 2 * 60_000 -> 5
            sinceSentMillis < 10 * 60_000 -> 20
            else -> 60
        }
    }
}
