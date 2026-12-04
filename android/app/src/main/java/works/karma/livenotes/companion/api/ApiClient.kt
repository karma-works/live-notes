package works.karma.livenotes.companion.api

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T, val code: Int) : ApiResult<T>

    /** The server answered with a non-2xx status; [message] is its `{"error":"…"}` text if any. */
    data class HttpError(val code: Int, val message: String?) : ApiResult<Nothing>

    /** No usable answer: no route (Tailscale off), timeout, TLS, or a garbled body. */
    data class NetworkError(val cause: IOException) : ApiResult<Nothing>
}

/** What the upload queue needs from the server; [ApiClient] implements it, tests fake it. */
interface QueueApi {
    suspend fun uploadAudio(id: String, recordedAt: String, file: File, mime: String): ApiResult<ItemStatus>
    suspend fun share(request: ShareRequest): ApiResult<ItemStatus>
    suspend fun item(id: String): ApiResult<ItemStatus>
}

/** Client for the companion API. One instance per pairing (base URL + token). */
class ApiClient(baseUrl: String, private val token: String, client: OkHttpClient = defaultClient) : QueueApi {
    private val base: HttpUrl = requireNotNull(normalizeBaseUrl(baseUrl)?.toHttpUrlOrNull()) { "invalid base URL" }
    private val http = client

    suspend fun ping(): ApiResult<Ping> = get(url("v1/ping"), Ping.serializer())

    override suspend fun uploadAudio(id: String, recordedAt: String, file: File, mime: String): ApiResult<ItemStatus> {
        val url = url("v1/audio").newBuilder()
            .addQueryParameter("id", id)
            .addQueryParameter("recorded_at", recordedAt)
            .build()
        // Streams from disk; the file is never loaded into memory.
        val body = file.asRequestBody(mime.toMediaType())
        val uploadClient = http.newBuilder()
            .writeTimeout(15, TimeUnit.MINUTES)
            .readTimeout(5, TimeUnit.MINUTES)
            .build()
        return execute(uploadClient, request(url).post(body).build(), ItemStatus.serializer())
    }

    override suspend fun share(request: ShareRequest): ApiResult<ItemStatus> {
        val json = ApiJson.encodeToString(ShareRequest.serializer(), request)
        val body = json.toRequestBody(JSON)
        return execute(http, request(url("v1/share")).post(body).build(), ItemStatus.serializer())
    }

    override suspend fun item(id: String): ApiResult<ItemStatus> =
        get(url("v1/items").newBuilder().addPathSegment(id).build(), ItemStatus.serializer())

    suspend fun notes(query: String?, limit: Int = 100): ApiResult<NoteList> {
        val b = url("v1/notes").newBuilder().addQueryParameter("limit", limit.toString())
        if (!query.isNullOrBlank()) b.addQueryParameter("q", query.trim())
        return get(b.build(), NoteList.serializer())
    }

    suspend fun note(path: String): ApiResult<Note> =
        get(url("v1/note").newBuilder().addQueryParameter("path", path).build(), Note.serializer())

    /** URL of an image in the notes folder; the image loader adds the bearer header. */
    fun fileUrl(path: String): String = url("v1/file").newBuilder().addQueryParameter("path", path).build().toString()

    private fun url(segments: String): HttpUrl = base.newBuilder().addPathSegments(segments).build()

    private fun request(url: HttpUrl) = Request.Builder().url(url).header("Authorization", "Bearer $token")

    private suspend fun <T> get(url: HttpUrl, serializer: KSerializer<T>): ApiResult<T> =
        execute(http, request(url).get().build(), serializer)

    /** Cancellable: cancelling the coroutine cancels the HTTP call (used for the share timeout). */
    private suspend fun <T> execute(client: OkHttpClient, request: Request, serializer: KSerializer<T>): ApiResult<T> =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(ApiResult.NetworkError(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { parse(it, serializer) }
                    } catch (e: IOException) {
                        ApiResult.NetworkError(e)
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }

    private fun <T> parse(response: Response, serializer: KSerializer<T>): ApiResult<T> {
        val text = response.body?.string().orEmpty()
        if (response.isSuccessful) {
            return try {
                ApiResult.Ok(ApiJson.decodeFromString(serializer, text), response.code)
            } catch (e: SerializationException) {
                ApiResult.NetworkError(IOException("invalid response", e))
            } catch (e: IllegalArgumentException) {
                ApiResult.NetworkError(IOException("invalid response", e))
            }
        }
        val message = try {
            ApiJson.decodeFromString(ErrorBody.serializer(), text).error
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return ApiResult.HttpError(response.code, message?.takeIf { it.isNotBlank() })
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        /** Accepts "minix.tailnet.ts.net", "https://minix…/" etc.; returns null if unusable. */
        fun normalizeBaseUrl(input: String): String? {
            var s = input.trim()
            if (s.isEmpty()) return null
            if (!s.contains("://")) s = "https://$s"
            val url = s.toHttpUrlOrNull() ?: return null
            if (url.host.isEmpty()) return null
            return url.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
        }
    }
}
