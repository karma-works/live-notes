package works.karma.livenotes.companion.queue

import works.karma.livenotes.companion.api.ApiResult
import works.karma.livenotes.companion.api.ItemStatus
import works.karma.livenotes.companion.api.QueueApi
import works.karma.livenotes.companion.api.ShareRequest

/**
 * State transitions of one queue item. Pure apart from the store and the API, so the rules are
 * unit-tested directly:
 * - network error, timeout, 5xx (and 401/403/408/429) → retry later, item unchanged;
 * - 2xx `pending` → PROCESSING (poll), `done` → removed with its audio, `error` → FAILED;
 * - 400/413 (and other 4xx on upload) → FAILED with the server's message;
 * - 404 on `/v1/items/{id}` → the server forgot it: upload again.
 */
class QueueProcessor(
    private val store: QueueStore,
    private val api: QueueApi,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Outcome { DONE, PROCESSING, RETRY, FAILED, SKIPPED }

    suspend fun process(item: QueueItem): Outcome = when (item.state) {
        ItemState.WAITING -> send(item)
        ItemState.PROCESSING -> poll(item)
        ItemState.RECORDING, ItemState.FAILED -> Outcome.SKIPPED
    }

    private suspend fun send(item: QueueItem): Outcome {
        val result = when (item.kind) {
            ItemKind.AUDIO -> {
                val file = store.audioFile(item)
                if (file == null || !file.exists()) {
                    store.put(item.copy(state = ItemState.FAILED, localError = LocalError.MISSING_AUDIO, error = null))
                    return Outcome.FAILED
                }
                api.uploadAudio(item.id, item.recordedAt.orEmpty(), file, item.mime ?: "audio/ogg")
            }
            ItemKind.SHARE -> api.share(ShareRequest(item.id, item.url, item.text, item.title))
        }
        return when (result) {
            is ApiResult.Ok -> apply(item.copy(sentAt = clock()), result.value)
            is ApiResult.NetworkError -> Outcome.RETRY
            is ApiResult.HttpError -> if (retryable(result.code)) Outcome.RETRY else reject(item, result)
        }
    }

    private suspend fun poll(item: QueueItem): Outcome = when (val result = api.item(item.id)) {
        is ApiResult.Ok -> apply(item, result.value)
        is ApiResult.NetworkError -> Outcome.RETRY
        is ApiResult.HttpError -> when {
            result.code == 404 -> {
                val again = item.copy(state = ItemState.WAITING, stage = null, progress = null)
                store.put(again)
                send(again)
            }
            result.code == 400 || result.code == 413 -> reject(item, result)
            else -> Outcome.RETRY
        }
    }

    private fun apply(item: QueueItem, status: ItemStatus): Outcome = when (status.status) {
        "done" -> {
            store.remove(item.id)
            Outcome.DONE
        }
        "error" -> {
            store.put(item.copy(state = ItemState.FAILED, error = status.error, localError = null, httpCode = null, stage = null))
            Outcome.FAILED
        }
        else -> {
            store.put(item.copy(state = ItemState.PROCESSING, stage = status.stage, progress = status.progress, error = null))
            Outcome.PROCESSING
        }
    }

    private fun reject(item: QueueItem, error: ApiResult.HttpError): Outcome {
        store.put(
            item.copy(
                state = ItemState.FAILED,
                error = error.message,
                localError = if (error.message == null) LocalError.REJECTED else null,
                httpCode = error.code,
            ),
        )
        return Outcome.FAILED
    }

    companion object {
        /** Statuses worth trying again without the user doing anything. */
        fun retryable(code: Int) = code >= 500 || code == 401 || code == 403 || code == 408 || code == 429

        /** User tapped "Send again". */
        fun resend(store: QueueStore, id: String) {
            val item = store.get(id) ?: return
            store.put(item.copy(state = ItemState.WAITING, error = null, localError = null, httpCode = null, stage = null, progress = null))
        }
    }
}
