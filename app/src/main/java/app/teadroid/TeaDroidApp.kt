package app.teadroid

import android.app.Application
import app.teadroid.data.GiteaApi
import app.teadroid.data.Graph
import app.teadroid.data.SessionStore
import app.teadroid.data.Updater
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.svg.SvgDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class TeaDroidApp : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        val session = SessionStore(this)
        Graph.session = session
        Graph.api = GiteaApi(session, File(cacheDir, "api"))
        Graph.updater = Updater(this)
        Graph.application = this

        // Open the TLS connection to the server while the UI is still starting up.
        if (session.isLoggedIn) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { Graph.api.version() }
            }
        }
    }

    // Images (avatars, README pictures, raw repo files) go through the authenticated OkHttp client,
    // so private-repo content loads too.
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { Graph.api.http }))
                add(SvgDecoder.Factory())
            }
            .build()
}
