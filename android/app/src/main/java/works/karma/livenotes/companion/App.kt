package works.karma.livenotes.companion

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

class App : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        Graph.init(this)
        Notifications.createChannels(this)
        // A recording cut off by a killed process is still a valid OGG file: send it anyway.
        Graph.queue.recoverInterrupted()
        Graph.kickQueue()
        // Re-pairing (a new address or token) sends what is waiting right away.
        Graph.scope.launch {
            Graph.pairing.pairing.drop(1).collect { if (it != null) Graph.kickQueue() }
        }
        // WorkManager waits for a network itself, but a run in backoff would wait longer than needed.
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (Graph.queue.items.value.isNotEmpty()) Graph.kickQueue()
                }
            },
        )
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { Graph.authClient })) }
        .crossfade(false)
        .build()
}
