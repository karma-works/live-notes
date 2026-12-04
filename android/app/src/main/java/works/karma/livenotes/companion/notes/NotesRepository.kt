package works.karma.livenotes.companion.notes

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import works.karma.livenotes.companion.api.ApiClient
import works.karma.livenotes.companion.api.ApiJson
import works.karma.livenotes.companion.api.ApiResult
import works.karma.livenotes.companion.api.Note
import works.karma.livenotes.companion.api.NoteSummary
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Why the server gave no answer; decides which sentence the UI shows. */
enum class Problem { UNREACHABLE, UNAUTHORIZED, OTHER }

sealed interface Loaded<out T> {
    data class Fresh<T>(val value: T) : Loaded<T>

    /** From the device cache because the server was not reachable; [savedAt] in epoch millis. */
    data class Cached<T>(val value: T, val savedAt: Long, val problem: Problem) : Loaded<T>
    data class Failed(val problem: Problem) : Loaded<Nothing>
}

/** Notes from the server, with the last list and every opened note kept on disk for offline reading. */
class NotesRepository(private val dir: File) {
    @Serializable
    private data class CachedList(val savedAt: Long, val notes: List<NoteSummary>)

    @Serializable
    private data class CachedNote(val savedAt: Long, val note: Note)

    init {
        File(dir, "notes").mkdirs()
    }

    suspend fun list(api: ApiClient, query: String): Loaded<List<NoteSummary>> {
        val q = query.trim()
        return when (val r = api.notes(q.ifEmpty { null })) {
            is ApiResult.Ok -> {
                if (q.isEmpty()) write(File(dir, "list.json"), ApiJson.encodeToString(CachedList.serializer(), CachedList(now(), r.value.notes)))
                Loaded.Fresh(r.value.notes)
            }
            else -> {
                val cached = read(File(dir, "list.json"), CachedList.serializer()) ?: return Loaded.Failed(problem(r))
                // Offline search: at least the titles of the cached list.
                val notes = if (q.isEmpty()) cached.notes else cached.notes.filter { it.title.contains(q, ignoreCase = true) }
                Loaded.Cached(notes, cached.savedAt, problem(r))
            }
        }
    }

    fun cachedList(): List<NoteSummary>? = read(File(dir, "list.json"), CachedList.serializer())?.notes

    suspend fun note(api: ApiClient, path: String): Loaded<Note> {
        val file = File(File(dir, "notes"), hash(path) + ".json")
        return when (val r = api.note(path)) {
            is ApiResult.Ok -> {
                write(file, ApiJson.encodeToString(CachedNote.serializer(), CachedNote(now(), r.value)))
                Loaded.Fresh(r.value)
            }
            else -> read(file, CachedNote.serializer())?.let { Loaded.Cached(it.note, it.savedAt, problem(r)) }
                ?: Loaded.Failed(problem(r))
        }
    }

    fun clear() {
        dir.deleteRecursively()
        File(dir, "notes").mkdirs()
    }

    private fun problem(r: ApiResult<*>): Problem = when (r) {
        is ApiResult.NetworkError -> Problem.UNREACHABLE
        is ApiResult.HttpError -> when {
            r.code == 401 -> Problem.UNAUTHORIZED
            r.code >= 500 -> Problem.UNREACHABLE
            else -> Problem.OTHER
        }
        is ApiResult.Ok -> Problem.OTHER
    }

    private fun now() = System.currentTimeMillis()

    private suspend fun write(file: File, text: String) = withContext(Dispatchers.IO) {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            tmp.renameTo(file)
        } catch (_: IOException) {
            // A missing cache only costs offline reading.
        }
    }

    private fun <T> read(file: File, serializer: kotlinx.serialization.KSerializer<T>): T? = try {
        if (file.exists()) ApiJson.decodeFromString(serializer, file.readText()) else null
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IOException) {
        null
    }

    private fun hash(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
}
