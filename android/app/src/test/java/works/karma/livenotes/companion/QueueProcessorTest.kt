package works.karma.livenotes.companion

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import works.karma.livenotes.companion.api.ApiResult
import works.karma.livenotes.companion.api.ItemStatus
import works.karma.livenotes.companion.api.QueueApi
import works.karma.livenotes.companion.api.ShareRequest
import works.karma.livenotes.companion.queue.ItemKind
import works.karma.livenotes.companion.queue.ItemState
import works.karma.livenotes.companion.queue.LocalError
import works.karma.livenotes.companion.queue.QueueItem
import works.karma.livenotes.companion.queue.QueueProcessor
import works.karma.livenotes.companion.queue.QueueProcessor.Outcome
import works.karma.livenotes.companion.queue.QueueStore
import java.io.File
import java.io.IOException

class QueueProcessorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** Answers from a script, one per call; records what was called. */
    private class FakeApi : QueueApi {
        val uploads = ArrayDeque<ApiResult<ItemStatus>>()
        val polls = ArrayDeque<ApiResult<ItemStatus>>()
        val calls = mutableListOf<String>()
        override suspend fun uploadAudio(id: String, recordedAt: String, file: File, mime: String): ApiResult<ItemStatus> {
            calls += "audio $id $recordedAt $mime ${file.name}"
            return uploads.removeFirst()
        }

        override suspend fun share(request: ShareRequest): ApiResult<ItemStatus> {
            calls += "share ${request.id} ${request.url}"
            return uploads.removeFirst()
        }

        override suspend fun item(id: String): ApiResult<ItemStatus> {
            calls += "item $id"
            return polls.removeFirst()
        }
    }

    private fun pending(stage: String = "queued") = ApiResult.Ok(ItemStatus("x", "pending", stage = stage), 202)
    private fun done() = ApiResult.Ok(ItemStatus("x", "done", path = "2026/12/a.md", title = "A"), 200)
    private fun error(msg: String) = ApiResult.Ok(ItemStatus("x", "error", error = msg), 200)
    private val offline = ApiResult.NetworkError(IOException("no route"))

    private fun audioItem(store: QueueStore, state: ItemState = ItemState.WAITING): Pair<QueueItem, File> {
        val item = QueueItem("rec-00000001", ItemKind.AUDIO, state, 1, recordedAt = "2026-12-04T10:12:00+01:00", audioFile = "audio.ogg", mime = "audio/ogg")
        store.put(item)
        val f = File(store.dir(item.id), "audio.ogg").apply { writeBytes(ByteArray(1000) { 1 }) }
        return item to f
    }

    @Test
    fun uploadThenPendingThenDoneDeletesAudioOnlyAtTheEnd() = runTest {
        val store = QueueStore(tmp.newFolder())
        val api = FakeApi()
        val p = QueueProcessor(store, api) { 42 }
        val (item, audio) = audioItem(store)

        api.uploads += pending()
        assertEquals(Outcome.PROCESSING, p.process(item))
        val sent = store.get(item.id)!!
        assertEquals(ItemState.PROCESSING, sent.state)
        assertEquals(42L, sent.sentAt)
        assertTrue("audio kept while pending", audio.exists())

        api.polls += pending("transcribing")
        assertEquals(Outcome.PROCESSING, p.process(sent))
        assertEquals("transcribing", store.get(item.id)!!.stage)
        assertTrue(audio.exists())

        api.polls += done()
        assertEquals(Outcome.DONE, p.process(store.get(item.id)!!))
        assertNull(store.get(item.id))
        assertFalse("audio deleted on done", audio.exists())
        assertEquals("audio rec-00000001 2026-12-04T10:12:00+01:00 audio/ogg audio.ogg", api.calls.first())
    }

    @Test
    fun networkErrorsAnd5xxAreRetriedWithoutChangingTheItem() = runTest {
        val store = QueueStore(tmp.newFolder())
        val api = FakeApi()
        val p = QueueProcessor(store, api)
        val (item, audio) = audioItem(store)
        for (r in listOf(offline, ApiResult.HttpError(503, "App beendet sich"), ApiResult.HttpError(500, null), ApiResult.HttpError(401, null))) {
            api.uploads += r
            assertEquals(Outcome.RETRY, p.process(item))
            assertEquals(ItemState.WAITING, store.get(item.id)!!.state)
        }
        // Same while polling.
        val processing = item.copy(state = ItemState.PROCESSING)
        store.put(processing)
        api.polls += offline
        assertEquals(Outcome.RETRY, p.process(processing))
        api.polls += ApiResult.HttpError(502, null)
        assertEquals(Outcome.RETRY, p.process(processing))
        assertEquals(ItemState.PROCESSING, store.get(item.id)!!.state)
        assertTrue(audio.exists())
    }

    @Test
    fun notFoundOnItemsUploadsAgain() = runTest {
        val store = QueueStore(tmp.newFolder())
        val api = FakeApi()
        val p = QueueProcessor(store, api)
        val (item, audio) = audioItem(store, ItemState.PROCESSING)
        api.polls += ApiResult.HttpError(404, "unknown item")
        api.uploads += pending()
        assertEquals(Outcome.PROCESSING, p.process(item))
        assertEquals(listOf("item ${item.id}", "audio ${item.id} 2026-12-04T10:12:00+01:00 audio/ogg audio.ogg"), api.calls)
        assertEquals(ItemState.PROCESSING, store.get(item.id)!!.state)
        assertTrue(audio.exists())
    }

    @Test
    fun notFoundOnItemsWhileOfflineStaysWaiting() = runTest {
        val store = QueueStore(tmp.newFolder())
        val api = FakeApi()
        val (item, _) = audioItem(store, ItemState.PROCESSING)
        api.polls += ApiResult.HttpError(404, null)
        api.uploads += offline
        assertEquals(Outcome.RETRY, QueueProcessor(store, api).process(item))
        assertEquals(ItemState.WAITING, store.get(item.id)!!.state)
    }

    @Test
    fun badRequestAndTooLargeStopWithTheServersMessage() = runTest {
        for ((code, msg) in listOf(400 to "Keine http(s)-URL.", 413 to "Datei zu groß.")) {
            val store = QueueStore(tmp.newFolder())
            val api = FakeApi()
            val (item, audio) = audioItem(store)
            api.uploads += ApiResult.HttpError(code, msg)
            assertEquals(Outcome.FAILED, QueueProcessor(store, api).process(item))
            val failed = store.get(item.id)!!
            assertEquals(ItemState.FAILED, failed.state)
            assertEquals(msg, failed.error)
            assertEquals(code, failed.httpCode)
            assertTrue("audio kept for 'send again'", audio.exists())
            // A failed item is not sent again by the worker.
            assertEquals(Outcome.SKIPPED, QueueProcessor(store, api).process(failed))
            assertEquals(1, api.calls.size)
        }
    }

    @Test
    fun badRequestWithoutMessageGetsALocalReason() = runTest {
        val store = QueueStore(tmp.newFolder())
        val api = FakeApi()
        val (item, _) = audioItem(store)
        api.uploads += ApiResult.HttpError(400, null)
        QueueProcessor(store, api).process(item)
        assertEquals(LocalError.REJECTED, store.get(item.id)!!.localError)
    }

    @Test
    fun serverErrorStatusStopsAndResendStartsOver() = runTest {
        val store = QueueStore(tmp.newFolder())
        val api = FakeApi()
        val p = QueueProcessor(store, api)
        val (item, audio) = audioItem(store, ItemState.PROCESSING)
        api.polls += error("Keine Sprache erkannt.")
        assertEquals(Outcome.FAILED, p.process(item))
        assertEquals("Keine Sprache erkannt.", store.get(item.id)!!.error)
        assertTrue(audio.exists())

        QueueProcessor.resend(store, item.id)
        val again = store.get(item.id)!!
        assertEquals(ItemState.WAITING, again.state)
        assertNull(again.error)
        api.uploads += done() // the server may answer done right away (known id)
        assertEquals(Outcome.DONE, p.process(again))
        assertFalse(audio.exists())
    }

    @Test
    fun missingAudioFails() = runTest {
        val store = QueueStore(tmp.newFolder())
        val api = FakeApi()
        val (item, audio) = audioItem(store)
        audio.delete()
        assertEquals(Outcome.FAILED, QueueProcessor(store, api).process(item))
        assertEquals(LocalError.MISSING_AUDIO, store.get(item.id)!!.localError)
        assertTrue(api.calls.isEmpty())
    }

    @Test
    fun sharesGoThroughTheSameRules() = runTest {
        val store = QueueStore(tmp.newFolder())
        val api = FakeApi()
        val item = QueueItem("share-0001", ItemKind.SHARE, ItemState.WAITING, 1, url = "https://x.com/a/status/1")
        store.put(item)
        api.uploads += offline
        assertEquals(Outcome.RETRY, QueueProcessor(store, api).process(item))
        api.uploads += pending("fetching")
        assertEquals(Outcome.PROCESSING, QueueProcessor(store, api).process(item))
        assertEquals("share share-0001 https://x.com/a/status/1", api.calls.last())
    }

    @Test
    fun interruptedRecordingsAreQueuedEmptyOnesDropped() {
        val store = QueueStore(tmp.newFolder())
        val (withAudio, _) = audioItem(store, ItemState.RECORDING)
        val empty = QueueItem("rec-empty-01", ItemKind.AUDIO, ItemState.RECORDING, 2, audioFile = "audio.ogg")
        store.put(empty)
        File(store.dir(empty.id), "audio.ogg").writeBytes(ByteArray(0))
        assertEquals(1, store.recoverInterrupted())
        assertEquals(ItemState.WAITING, store.get(withAudio.id)!!.state)
        assertNull(store.get(empty.id))
    }
}
