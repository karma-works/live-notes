package works.karma.livenotes.companion.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import works.karma.livenotes.companion.Graph
import works.karma.livenotes.companion.R
import works.karma.livenotes.companion.api.ApiClient
import works.karma.livenotes.companion.api.ApiResult
import works.karma.livenotes.companion.api.Note
import works.karma.livenotes.companion.api.NoteSummary
import works.karma.livenotes.companion.notes.Loaded
import works.karma.livenotes.companion.notes.Problem
import works.karma.livenotes.companion.pairing.PairLink
import works.karma.livenotes.companion.pairing.Pairing
import works.karma.livenotes.companion.queue.QueueItem
import works.karma.livenotes.companion.queue.QueueProcessor
import works.karma.livenotes.companion.queue.SendQueue

/** A one-off message for the snackbar. */
data class Message(@StringRes val text: Int, val arg: String? = null, val openSettings: Boolean = false)

data class NotesUi(
    val loading: Boolean = false,
    val notes: List<NoteSummary>? = null,
    /** Set when [notes] come from the device because the server did not answer. */
    val cachedAt: Long? = null,
    val problem: Problem? = null,
)

data class NoteUi(
    val summary: NoteSummary,
    val note: Note? = null,
    val loading: Boolean = true,
    val cachedAt: Long? = null,
    val failed: Boolean = false,
)

/** Server problems that need the user to act (shown as one line on the main screen). */
enum class ServerIssue { UNAUTHORIZED, OUTDATED }

@OptIn(FlowPreview::class)
class MainViewModel(app: Application) : AndroidViewModel(app) {
    val pairing: StateFlow<Pairing?> = Graph.pairing.pairing
    val queue: StateFlow<List<QueueItem>> = Graph.queue.items

    val query = MutableStateFlow("")
    val notes = MutableStateFlow(NotesUi(notes = Graph.notes.cachedList()))
    val openNote = MutableStateFlow<NoteUi?>(null)
    val serverIssue = MutableStateFlow<ServerIssue?>(null)
    val pairingBusy = MutableStateFlow(false)
    val pairingError = MutableStateFlow<Int?>(null)

    private val messageChannel = Channel<Message>(Channel.BUFFERED)
    val messages = messageChannel.receiveAsFlow()

    private var listJob: Job? = null
    private var noteJob: Job? = null

    init {
        viewModelScope.launch { query.drop(1).debounce(300).distinctUntilChanged().collect { refresh() } }
        // When an item is finished its note exists on the server: show it.
        viewModelScope.launch {
            queue.map { it.size }.distinctUntilChanged().drop(1).collect { refresh() }
        }
        viewModelScope.launch {
            pairing.collect { p ->
                if (p != null) {
                    checkServer(p)
                    refresh()
                }
            }
        }
    }

    fun refresh() {
        val api = Graph.api() ?: return
        listJob?.cancel()
        listJob = viewModelScope.launch {
            notes.value = notes.value.copy(loading = true)
            notes.value = when (val r = Graph.notes.list(api, query.value)) {
                is Loaded.Fresh -> NotesUi(notes = r.value)
                is Loaded.Cached -> NotesUi(notes = r.value, cachedAt = r.savedAt, problem = r.problem)
                is Loaded.Failed -> NotesUi(notes = null, problem = r.problem)
            }
            if (notes.value.problem == Problem.UNAUTHORIZED) serverIssue.value = ServerIssue.UNAUTHORIZED
        }
    }

    fun open(summary: NoteSummary) {
        val api = Graph.api() ?: return
        noteJob?.cancel()
        openNote.value = NoteUi(summary)
        noteJob = viewModelScope.launch {
            openNote.value = when (val r = Graph.notes.note(api, summary.path)) {
                is Loaded.Fresh -> NoteUi(summary, r.value, loading = false)
                is Loaded.Cached -> NoteUi(summary, r.value, loading = false, cachedAt = r.savedAt)
                is Loaded.Failed -> NoteUi(summary, loading = false, failed = true)
            }
        }
    }

    /** A link inside a note to another note (relative `.md` path, already resolved). */
    fun openPath(path: String) = open(NoteSummary(path = path, title = path.substringAfterLast('/').removeSuffix(".md")))

    fun closeNote() {
        noteJob?.cancel()
        openNote.value = null
    }

    fun fileUrl(path: String): String = Graph.api()?.fileUrl(path) ?: path

    private suspend fun checkServer(p: Pairing) {
        serverIssue.value = when (val r = ApiClient(p.baseUrl, p.token).ping()) {
            is ApiResult.Ok -> if (r.value.api < MIN_API) ServerIssue.OUTDATED else null
            is ApiResult.HttpError -> if (r.code == 401) ServerIssue.UNAUTHORIZED else null
            is ApiResult.NetworkError -> null // offline is shown where it matters (list, queue)
        }
    }

    /** From the QR code (deep link). */
    fun pairFromLink(link: String) {
        val p = PairLink.parse(link)
        if (p == null) {
            messageChannel.trySend(Message(R.string.pair_invalid_link))
            return
        }
        pair(p, fromLink = true)
    }

    /** Manual fallback: address and key typed in. */
    fun pairManually(address: String, key: String) {
        val url = ApiClient.normalizeBaseUrl(address)
        if (url == null || key.isBlank()) {
            pairingError.value = R.string.pair_fields_missing
            return
        }
        pair(Pairing(url, key.trim()), fromLink = false)
    }

    private fun pair(p: Pairing, fromLink: Boolean) {
        pairingBusy.value = true
        pairingError.value = null
        viewModelScope.launch {
            val host = p.baseUrl.substringAfter("://")
            val error: Int? = when (val r = ApiClient(p.baseUrl, p.token).ping()) {
                is ApiResult.Ok -> if (r.value.api < MIN_API) R.string.server_outdated else null
                is ApiResult.HttpError -> if (r.code == 401) R.string.pair_rejected else R.string.pair_not_live_notes
                is ApiResult.NetworkError -> {
                    // Tailscale may be off right now. A QR code is trustworthy, so keep it;
                    // a typed address is only kept once it answers.
                    if (fromLink) {
                        save(p)
                        messageChannel.send(Message(R.string.paired_offline, host))
                        pairingBusy.value = false
                        return@launch
                    }
                    R.string.pair_unreachable
                }
            }
            pairingBusy.value = false
            if (error != null) {
                pairingError.value = error
                if (fromLink) messageChannel.send(Message(error))
            } else {
                save(p)
                messageChannel.send(Message(R.string.paired_ok, host))
            }
        }
    }

    private fun save(p: Pairing) {
        if (Graph.pairing.pairing.value?.baseUrl != p.baseUrl) {
            Graph.notes.clear()
            notes.value = NotesUi()
        }
        serverIssue.value = null
        Graph.pairing.save(p)
    }

    fun disconnect() {
        Graph.pairing.clear()
        Graph.notes.clear()
        notes.value = NotesUi()
        serverIssue.value = null
        openNote.value = null
    }

    fun resend(id: String) {
        QueueProcessor.resend(Graph.queue, id)
        viewModelScope.launch(Dispatchers.IO) { SendQueue.kick(getApplication()) }
    }

    fun discard(id: String) = Graph.queue.remove(id)

    fun showMessage(m: Message) {
        messageChannel.trySend(m)
    }

    companion object {
        const val MIN_API = 2
    }
}
