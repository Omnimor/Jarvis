package app.jarvis.mobile.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.jarvis.mobile.JLog
import app.jarvis.mobile.detection.ForegroundAppMonitor
import app.jarvis.mobile.graph
import kotlinx.coroutines.launch

/**
 * Starts watching for games again after the phone restarts ("Start with phone") or Jarvis was updated.
 * Only the watching starts: Android does not let a capture start without the user, and since Android 15
 * not even its foreground service from here.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        val graph = context.graph
        graph.scope.launch {
            try {
                val settings = graph.settings.load()
                val wanted = settings.autoArm && (settings.startOnBoot || action == Intent.ACTION_MY_PACKAGE_REPLACED)
                if (wanted && ForegroundAppMonitor.hasAccess(context)) {
                    JLog.i("Watching for games again after ${if (action == Intent.ACTION_BOOT_COMPLETED) "a restart" else "an update"}")
                    ArmService.start(context)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
