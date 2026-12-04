package works.karma.livenotes.companion

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import works.karma.livenotes.companion.api.ApiClient
import works.karma.livenotes.companion.notes.NotesRepository
import works.karma.livenotes.companion.pairing.Pairing
import works.karma.livenotes.companion.pairing.PairingStore
import works.karma.livenotes.companion.queue.QueueStore
import works.karma.livenotes.companion.queue.SendQueue
import java.io.File

/** Process-wide objects, created once in [App.onCreate]. */
object Graph {
    lateinit var appContext: Context
        private set
    lateinit var pairing: PairingStore
        private set
    lateinit var queue: QueueStore
        private set
    lateinit var notes: NotesRepository
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Adds the bearer token, but only to requests for the paired server (images in notes). */
    val authClient: OkHttpClient by lazy {
        ApiClient.defaultClient.newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val p = pairing.pairing.value
                val base = p?.baseUrl?.toHttpUrlOrNull()
                if (p != null && base != null && req.url.host == base.host && req.url.port == base.port) {
                    chain.proceed(req.newBuilder().header("Authorization", "Bearer ${p.token}").build())
                } else {
                    chain.proceed(req)
                }
            }
            .build()
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        pairing = PairingStore(appContext)
        queue = QueueStore(File(appContext.filesDir, "queue"))
        notes = NotesRepository(File(appContext.filesDir, "notes-cache"))
    }

    fun api(p: Pairing? = pairing.pairing.value): ApiClient? = p?.let { ApiClient(it.baseUrl, it.token) }

    fun kickQueue() {
        scope.launch(Dispatchers.IO) { SendQueue.kick(appContext) }
    }
}
