package works.karma.livenotes.companion.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** JSON as the server speaks it (docs/companion-api.md). Unknown fields are ignored, nulls omitted. */
val ApiJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

@Serializable
data class Ping(val app: String? = null, val version: String? = null, val api: Int = 0)

/** Status of one queue item on the server (`GET /v1/items/{id}` and upload answers). */
@Serializable
data class ItemStatus(
    val id: String = "",
    val status: String,
    val stage: String? = null,
    val progress: Double? = null,
    val path: String? = null,
    val title: String? = null,
    val error: String? = null,
)

@Serializable
data class ShareRequest(val id: String, val url: String? = null, val text: String? = null, val title: String? = null)

@Serializable
data class NoteSummary(val path: String, val title: String, val created: String? = null, val snippet: String? = null)

@Serializable
data class NoteList(val notes: List<NoteSummary> = emptyList())

@Serializable
data class Note(val path: String, val title: String, val created: String? = null, val content: String)

@Serializable
data class ErrorBody(val error: String? = null)
