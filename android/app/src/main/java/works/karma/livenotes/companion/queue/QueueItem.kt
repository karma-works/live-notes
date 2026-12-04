package works.karma.livenotes.companion.queue

import kotlinx.serialization.Serializable

@Serializable
enum class ItemKind { AUDIO, SHARE }

@Serializable
enum class ItemState {
    /** Audio is still being written by the recording service. */
    RECORDING,

    /** Must be sent (again). */
    WAITING,

    /** Sent; the server is working on it. Polled via `GET /v1/items/{id}`. */
    PROCESSING,

    /** Server said `error`, 400 or 413. Not retried until the user says so. */
    FAILED,
}

/** Errors the phone detects itself (the server's are shown verbatim). */
@Serializable
enum class LocalError { MISSING_AUDIO, REJECTED }

/** One entry of the upload queue, stored as `item.json` in its own directory. */
@Serializable
data class QueueItem(
    val id: String,
    val kind: ItemKind,
    val state: ItemState,
    /** Epoch millis when the item was created on the phone. */
    val createdAt: Long,
    /** RFC 3339 start of the recording (audio only). */
    val recordedAt: String? = null,
    /** File name inside the item directory (audio only). */
    val audioFile: String? = null,
    val mime: String? = null,
    val url: String? = null,
    val text: String? = null,
    val title: String? = null,
    val stage: String? = null,
    val progress: Double? = null,
    val error: String? = null,
    val localError: LocalError? = null,
    /** HTTP status of the rejection, if the server rejected the item. */
    val httpCode: Int? = null,
    /** Epoch millis of the last successful upload (drives the polling interval). */
    val sentAt: Long? = null,
)
