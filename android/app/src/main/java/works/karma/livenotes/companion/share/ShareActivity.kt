package works.karma.livenotes.companion.share

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import works.karma.livenotes.companion.Graph
import works.karma.livenotes.companion.R
import works.karma.livenotes.companion.api.ApiClient
import works.karma.livenotes.companion.queue.ItemKind
import works.karma.livenotes.companion.queue.ItemState
import works.karma.livenotes.companion.queue.QueueItem
import works.karma.livenotes.companion.queue.QueueProcessor
import works.karma.livenotes.companion.queue.SendQueue
import java.util.UUID

/**
 * Share target without UI of its own: stores the shared text in the queue, tries to send it at
 * once (a few seconds at most), says in one Toast what happened and closes.
 */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return finish()
        val shared = intent?.takeIf { it.action == Intent.ACTION_SEND }?.let {
            SharedTextParser.parse(it.getStringExtra(Intent.EXTRA_TEXT), it.getStringExtra(Intent.EXTRA_SUBJECT))
        }
        if (shared == null) {
            Toast.makeText(this, R.string.share_empty, Toast.LENGTH_SHORT).show()
            return finish()
        }
        val item = QueueItem(
            id = UUID.randomUUID().toString(),
            kind = ItemKind.SHARE,
            state = ItemState.WAITING,
            createdAt = System.currentTimeMillis(),
            url = shared.url,
            text = shared.text,
            title = shared.title,
        )
        Graph.queue.put(item)
        val pairing = Graph.pairing.pairing.value
        if (pairing == null) {
            Toast.makeText(this, R.string.share_not_paired, Toast.LENGTH_LONG).show()
            return finish()
        }
        lifecycleScope.launch {
            val outcome = withTimeoutOrNull(SEND_TIMEOUT_MS) {
                QueueProcessor(Graph.queue, ApiClient(pairing.baseUrl, pairing.token)).process(item)
            }
            val sent = outcome == QueueProcessor.Outcome.PROCESSING || outcome == QueueProcessor.Outcome.DONE
            val message = when {
                sent -> R.string.share_sent
                outcome == QueueProcessor.Outcome.FAILED -> R.string.share_failed
                else -> R.string.share_queued
            }
            Toast.makeText(this@ShareActivity, message, Toast.LENGTH_SHORT).show()
            withContext(Dispatchers.IO) { SendQueue.kick(applicationContext) }
            finish()
        }
    }

    private companion object {
        const val SEND_TIMEOUT_MS = 4_000L
    }
}
