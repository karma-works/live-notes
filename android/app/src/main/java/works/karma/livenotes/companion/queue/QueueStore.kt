package works.karma.livenotes.companion.queue

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerializationException
import works.karma.livenotes.companion.api.ApiJson
import java.io.File
import java.io.IOException

/**
 * The queue on disk: `<root>/<id>/item.json` plus, for recordings, the audio file next to it.
 * Everything is written here first, before any network call.
 */
class QueueStore(private val root: File) {
    private val state = MutableStateFlow<List<QueueItem>>(emptyList())

    /** All items, oldest first. Updated on every change. */
    val items: StateFlow<List<QueueItem>> = state

    init {
        root.mkdirs()
        publish()
    }

    fun dir(id: String) = File(root, id)

    fun audioFile(item: QueueItem): File? = item.audioFile?.let { File(dir(item.id), it) }

    @Synchronized
    fun put(item: QueueItem) {
        val d = dir(item.id)
        d.mkdirs()
        val tmp = File(d, "item.json.tmp")
        tmp.writeText(ApiJson.encodeToString(QueueItem.serializer(), item))
        if (!tmp.renameTo(File(d, "item.json"))) throw IOException("cannot write ${item.id}")
        publish()
    }

    @Synchronized
    fun get(id: String): QueueItem? = read(dir(id))

    @Synchronized
    fun list(): List<QueueItem> = (root.listFiles()?.mapNotNull { if (it.isDirectory) read(it) else null } ?: emptyList())
        .sortedBy { it.createdAt }

    /** Removes the item and its audio. Only called on `done` or when the user discards it. */
    @Synchronized
    fun remove(id: String) {
        dir(id).deleteRecursively()
        publish()
    }

    /**
     * After a process start no recording can be running, so every RECORDING item was cut off
     * (process killed). OGG stays readable, so queue it anyway; drop it if nothing was written.
     */
    @Synchronized
    fun recoverInterrupted(): Int {
        var n = 0
        for (item in list().filter { it.state == ItemState.RECORDING }) {
            val audio = audioFile(item)
            if (audio == null || !audio.exists() || audio.length() == 0L) {
                remove(item.id)
            } else {
                put(item.copy(state = ItemState.WAITING))
                n++
            }
        }
        return n
    }

    private fun read(d: File): QueueItem? {
        val f = File(d, "item.json")
        if (!f.exists()) return null
        return try {
            ApiJson.decodeFromString(QueueItem.serializer(), f.readText())
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun publish() {
        state.value = list()
    }
}
