package app.jarvis.mobile

import android.app.Application
import android.content.Context

class JarvisApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        graph.notifications.ensureChannels()
        graph.overlay.start()
        JLog.i("Jarvis Mobile ${BuildConfig.VERSION_NAME} started")
    }
}

val Context.graph: AppGraph get() = (applicationContext as JarvisApp).graph
