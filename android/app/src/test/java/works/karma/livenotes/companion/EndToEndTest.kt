package works.karma.livenotes.companion

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import works.karma.livenotes.companion.api.ApiClient
import works.karma.livenotes.companion.api.ApiResult
import works.karma.livenotes.companion.queue.ItemKind
import works.karma.livenotes.companion.queue.ItemState
import works.karma.livenotes.companion.queue.QueueItem
import works.karma.livenotes.companion.queue.QueueProcessor
import works.karma.livenotes.companion.queue.QueueProcessor.Outcome
import works.karma.livenotes.companion.queue.QueueStore
import java.io.File

/**
 * The real HTTP client and queue against a fake Live Notes that follows docs/companion-api.md:
 * idempotent ids, pending → done after a few polls, and a server that "forgets" an item.
 */
class EndToEndTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val token = "secret-token"

    /** id → number of polls until done */
    private val items = mutableMapOf<String, Int>()
    private val bodies = mutableMapOf<String, Long>()
    private var forgetOnce = mutableSetOf<String>()

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(items) { handle(request) }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun status(id: String): String {
        val left = items.getValue(id)
        return if (left <= 0) """{"id":"$id","status":"done","path":"2026/12/x.md","title":"X"}"""
        else """{"id":"$id","status":"pending","stage":"transcribing","progress":0.5}"""
    }

    private fun handle(r: RecordedRequest): MockResponse {
        if (r.getHeader("Authorization") != "Bearer $token") return json(401, """{"error":"token"}""")
        val url = r.requestUrl!!
        return when {
            url.encodedPath == "/v1/ping" -> json(200, """{"app":"live-notes","version":"1.9.0","api":2}""")
            url.encodedPath == "/v1/audio" && r.method == "POST" -> {
                val id = url.queryParameter("id")!!
                if (url.queryParameter("recorded_at").isNullOrEmpty()) return json(400, """{"error":"recorded_at fehlt"}""")
                if (r.getHeader("Content-Type") != "audio/ogg") return json(400, """{"error":"type"}""")
                if (id in items) return json(200, status(id))
                bodies[id] = r.bodySize
                items[id] = 2
                json(202, status(id))
            }
            url.encodedPath == "/v1/share" && r.method == "POST" -> {
                val o = Json.parseToJsonElement(r.body.readUtf8()).jsonObject
                val id = o["id"]!!.jsonPrimitive.content
                if (o["url"] == null && o["text"] == null) return json(400, """{"error":"Leere Anfrage."}""")
                if (id !in items) items[id] = 1
                json(if (items[id] == 1) 202 else 200, status(id))
            }
            url.encodedPath.startsWith("/v1/items/") -> {
                val id = url.pathSegments.last()
                if (id in forgetOnce) {
                    forgetOnce.remove(id)
                    items.remove(id)
                }
                if (id !in items) return json(404, """{"error":"unknown item"}""")
                items[id] = items.getValue(id) - 1
                json(200, status(id))
            }
            else -> json(404, """{"error":"not found"}""")
        }
    }

    private fun api(tok: String = token) = ApiClient(server.url("/").toString(), tok)

    private fun recording(store: QueueStore, id: String): File {
        store.put(QueueItem(id, ItemKind.AUDIO, ItemState.WAITING, 1, recordedAt = "2026-12-04T10:12:00+01:00", audioFile = "audio.ogg", mime = "audio/ogg"))
        return File(store.dir(id), "audio.ogg").apply { writeBytes(ByteArray(256 * 1024) { (it % 251).toByte() }) }
    }

    /** What the worker does, run until nothing is left or a run asks for a retry. */
    private suspend fun drain(p: QueueProcessor, store: QueueStore, maxRuns: Int = 10): List<Outcome> {
        val outcomes = mutableListOf<Outcome>()
        repeat(maxRuns) {
            val todo = store.list().filter { it.state == ItemState.WAITING || it.state == ItemState.PROCESSING }
            if (todo.isEmpty()) return outcomes
            todo.forEach { outcomes += p.process(it) }
        }
        return outcomes
    }

    @Test
    fun pingReportsApiVersion() = runTest {
        val r = api().ping()
        assertTrue(r is ApiResult.Ok && r.value.api == 2)
        assertEquals(401, (api("wrong").ping() as ApiResult.HttpError).code)
    }

    @Test
    fun audioUploadPendingDone() = runTest {
        val store = QueueStore(tmp.newFolder())
        val audio = recording(store, "rec-aaaaaaaa")
        val outcomes = drain(QueueProcessor(store, api()), store)
        assertEquals(listOf(Outcome.PROCESSING, Outcome.PROCESSING, Outcome.DONE), outcomes)
        assertEquals(256L * 1024, bodies["rec-aaaaaaaa"])
        assertFalse(audio.exists())
        assertTrue(store.list().isEmpty())
        val upload = server.takeRequest()
        assertEquals("2026-12-04T10:12:00+01:00", upload.requestUrl!!.queryParameter("recorded_at"))
    }

    @Test
    fun reUploadAfterServerForgotTheItem() = runTest {
        val store = QueueStore(tmp.newFolder())
        val audio = recording(store, "rec-bbbbbbbb")
        val p = QueueProcessor(store, api())
        assertEquals(Outcome.PROCESSING, p.process(store.get("rec-bbbbbbbb")!!))
        forgetOnce += "rec-bbbbbbbb"
        // 404 on /v1/items → upload again in the same step.
        assertEquals(Outcome.PROCESSING, p.process(store.get("rec-bbbbbbbb")!!))
        assertTrue(audio.exists())
        assertEquals(listOf(Outcome.PROCESSING, Outcome.DONE), drain(p, store))
        assertFalse(audio.exists())
        val paths = (1..server.requestCount).map { server.takeRequest().requestUrl!!.encodedPath }
        assertEquals(listOf("/v1/audio", "/v1/items/rec-bbbbbbbb", "/v1/audio", "/v1/items/rec-bbbbbbbb", "/v1/items/rec-bbbbbbbb"), paths)
    }

    @Test
    fun sendingTwiceCreatesNoSecondItem() = runTest {
        val store = QueueStore(tmp.newFolder())
        recording(store, "rec-cccccccc")
        val p = QueueProcessor(store, api())
        p.process(store.get("rec-cccccccc")!!)
        // The phone did not get the answer (e.g. timeout) and sends again: server answers 200.
        QueueProcessor.resend(store, "rec-cccccccc")
        assertEquals(Outcome.PROCESSING, p.process(store.get("rec-cccccccc")!!))
        assertEquals(1, items.size)
    }

    @Test
    fun shareAndRejectedShare() = runTest {
        val store = QueueStore(tmp.newFolder())
        store.put(QueueItem("share-ok-01", ItemKind.SHARE, ItemState.WAITING, 1, url = "https://x.com/a/status/1"))
        store.put(QueueItem("share-bad-01", ItemKind.SHARE, ItemState.WAITING, 2))
        val outcomes = drain(QueueProcessor(store, api()), store)
        assertTrue(Outcome.DONE in outcomes)
        assertNull(store.get("share-ok-01"))
        val bad = store.get("share-bad-01")!!
        assertEquals(ItemState.FAILED, bad.state)
        assertEquals("Leere Anfrage.", bad.error)
    }

    @Test
    fun unreachableServerMeansRetry() = runTest {
        val store = QueueStore(tmp.newFolder())
        val audio = recording(store, "rec-dddddddd")
        val dead = ApiClient("http://127.0.0.1:1", token)
        assertEquals(Outcome.RETRY, QueueProcessor(store, dead).process(store.get("rec-dddddddd")!!))
        assertEquals(ItemState.WAITING, store.get("rec-dddddddd")!!.state)
        assertTrue(audio.exists())
    }

    @Test
    fun notesAndFileUrls() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                return when (url.encodedPath) {
                    "/v1/notes" -> json(200, """{"notes":[{"path":"2026/12/a.md","title":"A","created":"2026-12-04T10:12:00+01:00","snippet":"${url.queryParameter("q") ?: ""}"}]}""")
                    "/v1/note" -> json(200, """{"path":"${url.queryParameter("path")}","title":"A","content":"---\ntitle: A\n---\n# A\n"}""")
                    else -> json(404, """{"error":"x"}""")
                }
            }
        }
        val notes = api().notes("budget") as ApiResult.Ok
        assertEquals("budget", notes.value.notes.single().snippet)
        val note = api().note("2026/12/a b.md") as ApiResult.Ok
        assertEquals("2026/12/a b.md", note.value.path)
        assertTrue(api().fileUrl("2026/12/assets/x.png").endsWith("/v1/file?path=2026%2F12%2Fassets%2Fx.png"))
    }
}
