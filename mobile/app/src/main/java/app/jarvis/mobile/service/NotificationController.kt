package app.jarvis.mobile.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.jarvis.mobile.R
import app.jarvis.mobile.ui.MainActivity

/** Builds and posts Jarvis' notifications. */
class NotificationController(private val context: Context) {

    private val manager = NotificationManagerCompat.from(context)

    fun ensureChannels() {
        manager.createNotificationChannelsCompat(
            listOf(
                // Default importance, but silent: Android collapses low-importance notifications into a
                // "Silent" section where the Clip / Pause / Stop buttons are hidden until expanded.
                NotificationChannelCompat.Builder(CHANNEL_CAPTURE, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(context.getString(R.string.channel_capture))
                    .setDescription(context.getString(R.string.channel_capture_description))
                    .setSound(null, null)
                    .setVibrationEnabled(false)
                    .setLightsEnabled(false)
                    .setShowBadge(false)
                    .build(),
                NotificationChannelCompat.Builder(CHANNEL_CLIPS, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName(context.getString(R.string.channel_clips))
                    .setDescription(context.getString(R.string.channel_clips_description))
                    .build(),
            ),
        )
    }

    /** True if Android shows Jarvis' notifications (Android 13+ asks the user). */
    fun canPost(): Boolean =
        manager.areNotificationsEnabled() &&
            (
                Build.VERSION.SDK_INT < 33 ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                )

    /** The ongoing notification of the capture service; its text and buttons follow [state]. */
    fun capture(state: CaptureState): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_CAPTURE)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp())
        val info = state.info
        when (state.status) {
            CaptureStatus.WAITING_FOR_CONSENT -> builder
                .setContentTitle(context.getString(R.string.notif_waiting_title))
                .setContentText(context.getString(R.string.notif_waiting_text))
                .addAction(action(R.drawable.ic_action_stop, R.string.action_stop, CaptureService.ACTION_STOP))
            CaptureStatus.STARTING -> builder
                .setContentTitle(context.getString(R.string.notif_starting_title))
            CaptureStatus.RECORDING -> {
                val details = mutableListOf<String>()
                if (info != null) details += context.getString(R.string.notif_recording_text, info.bufferSeconds, info.height, info.fps)
                if (state.contentHidden) details += context.getString(R.string.notif_content_hidden)
                if (state.savingClips > 0) details += context.getString(R.string.notif_saving)
                builder
                    .setContentTitle(context.getString(R.string.notif_recording_title))
                    .setContentText(details.joinToString(" · "))
                    .addAction(action(R.drawable.ic_action_clip, R.string.action_clip, CaptureService.ACTION_CLIP))
                    .addAction(action(R.drawable.ic_action_pause, R.string.action_pause, CaptureService.ACTION_PAUSE))
                    .addAction(action(R.drawable.ic_action_stop, R.string.action_stop, CaptureService.ACTION_STOP))
            }
            CaptureStatus.PAUSED -> builder
                .setContentTitle(context.getString(R.string.notif_paused_title))
                .setContentText(context.getString(R.string.notif_paused_text))
                .addAction(action(R.drawable.ic_action_resume, R.string.action_resume, CaptureService.ACTION_RESUME))
                .addAction(action(R.drawable.ic_action_stop, R.string.action_stop, CaptureService.ACTION_STOP))
            CaptureStatus.STOPPING, CaptureStatus.IDLE -> builder
                .setContentTitle(context.getString(R.string.notif_stopping_title))
        }
        return builder.build()
    }

    @SuppressLint("MissingPermission") // checked by canPost()
    fun showCapture(state: CaptureState) {
        if (canPost()) manager.notify(ID_CAPTURE, capture(state))
    }

    @SuppressLint("MissingPermission") // checked by canPost()
    fun clipSaved(clip: SavedClip) {
        if (!canPost()) return
        val uri = clip.uri.toUri()
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val notification = NotificationCompat.Builder(context, CHANNEL_CLIPS)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle(context.getString(R.string.notif_clip_saved_title, (clip.durationMs + 500) / 1000))
            .setContentText(clip.displayName)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, REQUEST_VIEW_CLIP, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        manager.notify(ID_CLIP_RESULT, notification)
    }

    @SuppressLint("MissingPermission") // checked by canPost()
    fun clipFailed(message: String) {
        if (!canPost()) return
        val notification = NotificationCompat.Builder(context, CHANNEL_CLIPS)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle(context.getString(R.string.notif_clip_failed_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        manager.notify(ID_CLIP_RESULT, notification)
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_OPEN_APP,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(icon: Int, label: Int, serviceAction: String): NotificationCompat.Action {
        val intent = CaptureService.actionIntent(context, serviceAction)
        val pending = PendingIntent.getService(
            context,
            serviceAction.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Action.Builder(icon, context.getString(label), pending).build()
    }

    companion object {
        const val CHANNEL_CAPTURE = "capture"
        const val CHANNEL_CLIPS = "clips"
        const val ID_CAPTURE = 1
        const val ID_CLIP_RESULT = 2
        private const val REQUEST_OPEN_APP = 1
        private const val REQUEST_VIEW_CLIP = 2
    }
}
