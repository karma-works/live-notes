package works.karma.livenotes.companion.record

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import works.karma.livenotes.companion.Graph
import works.karma.livenotes.companion.Notifications
import works.karma.livenotes.companion.R
import works.karma.livenotes.companion.queue.ItemKind
import works.karma.livenotes.companion.queue.ItemState
import works.karma.livenotes.companion.queue.QueueItem
import works.karma.livenotes.companion.ui.MainActivity
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Records the room as OGG/Opus while the screen is off or the app is in the background:
 * a foreground service of type microphone, an ongoing notification with the running time and
 * a Stop action, and a partial wake lock. The file lives in its queue item from the first byte,
 * so a killed process still leaves a sendable recording behind.
 */
class RecordingService : LifecycleService() {
    private var recorder: MediaRecorder? = null
    private var item: QueueItem? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var levelJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> if (recorder == null) begin() else Unit
            ACTION_STOP -> finish()
            else -> if (recorder == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    private fun begin() {
        val started = OffsetDateTime.now()
        val startedElapsed = SystemClock.elapsedRealtime()
        // Foreground first: Android requires it within seconds of startForegroundService.
        ServiceCompat.startForeground(
            this,
            Notifications.ID_RECORDING,
            notification(System.currentTimeMillis()),
            if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
        val newItem = QueueItem(
            id = UUID.randomUUID().toString(),
            kind = ItemKind.AUDIO,
            state = ItemState.RECORDING,
            createdAt = System.currentTimeMillis(),
            recordedAt = Recording.rfc3339(started),
            audioFile = AUDIO_FILE,
            mime = "audio/ogg",
        )
        Graph.queue.put(newItem)
        val file = File(Graph.queue.dir(newItem.id), AUDIO_FILE)
        val rec = newRecorder()
        try {
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.OGG)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            rec.setAudioChannels(1)
            rec.setAudioSamplingRate(48_000)
            rec.setAudioEncodingBitRate(32_000)
            rec.setOutputFile(file)
            rec.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "recorder error $what/$extra")
                finish()
            }
            rec.prepare()
            rec.start()
        } catch (e: Exception) {
            // IllegalStateException / IOException / RuntimeException: mic busy or not allowed.
            Log.e(TAG, "cannot start recording", e)
            rec.release()
            Graph.queue.remove(newItem.id)
            Recording.startFailed.value = true
            stopForegroundAndSelf()
            return
        }
        recorder = rec
        item = newItem
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveNotes:recording")
            .apply { acquire(MAX_WAKE_MS) }
        Recording.activeState.value = Recording.Active(newItem.id, startedElapsed)
        levelJob = lifecycleScope.launch {
            while (isActive) {
                Recording.levelState.value = Recording.levelOf(recorder?.maxAmplitude ?: 0)
                delay(100)
            }
        }
    }

    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()

    private fun finish() {
        val rec = recorder
        val current = item
        recorder = null
        item = null
        levelJob?.cancel()
        Recording.levelState.value = 0f
        if (rec != null && current != null) {
            val ok = try {
                rec.stop()
                true
            } catch (e: RuntimeException) {
                Log.w(TAG, "stop failed (no audio yet?)", e)
                false
            }
            rec.release()
            val file = Graph.queue.audioFile(current)
            if (ok || (file != null && file.length() > 0)) {
                Graph.queue.put(current.copy(state = ItemState.WAITING))
                Graph.kickQueue()
            } else {
                Graph.queue.remove(current.id)
            }
        }
        Recording.activeState.value = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForegroundAndSelf()
    }

    private fun stopForegroundAndSelf() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (recorder != null) finish()
        super.onDestroy()
    }

    private fun notification(startedWallClock: Long) = NotificationCompat.Builder(this, Notifications.CHANNEL_RECORDING)
        .setSmallIcon(R.drawable.ic_stat_record)
        .setContentTitle(getString(R.string.recording_notification))
        .setWhen(startedWallClock)
        .setUsesChronometer(true)
        .setShowWhen(true)
        .setOngoing(true)
        .setSilent(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .addAction(
            0,
            getString(R.string.record_stop),
            PendingIntent.getService(this, 1, stopIntent(this), PendingIntent.FLAG_IMMUTABLE),
        )
        .build()

    companion object {
        private const val TAG = "RecordingService"
        private const val AUDIO_FILE = "audio.ogg"
        private const val ACTION_START = "works.karma.livenotes.companion.START"
        private const val ACTION_STOP = "works.karma.livenotes.companion.STOP"
        private const val MAX_WAKE_MS = 12L * 60 * 60 * 1000

        fun start(context: Context) {
            context.startForegroundService(Intent(context, RecordingService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.startService(stopIntent(context))
        }

        private fun stopIntent(context: Context) = Intent(context, RecordingService::class.java).setAction(ACTION_STOP)
    }
}

