package app.jarvis.mobile.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import app.jarvis.mobile.R
import app.jarvis.mobile.capture.CaptureActivity
import app.jarvis.mobile.ui.MainActivity

/**
 * Builds and posts Jarvis' notifications.
 *
 * The arming service and the capture service share one ongoing notification ([ID_MAIN]), so the user
 * only ever sees one. Both post what [main] builds from the combined state, so neither overwrites the
 * other with something out of date:
 *
 * | State            | Text                          | Buttons                  | Tap                  |
 * |------------------|-------------------------------|--------------------------|----------------------|
 * | Watching         | Watching for games            | Turn off                 | opens Jarvis         |
 * | Armed            | Armed: tap to start           | Start, Not now           | starts capture       |
 * | Recording buffer | Recording buffer              | Clip, Pause buffer, Stop | opens control panel  |
 * | Paused           | Paused                        | Resume, Stop             | opens control panel  |
 */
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
                // Low: while no game is open, the notification Android requires stays out of the way.
                NotificationChannelCompat.Builder(CHANNEL_WATCHING, NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName(context.getString(R.string.channel_watching))
                    .setDescription(context.getString(R.string.channel_watching_description))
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

    /** The ongoing notification for the combined state of capture and arming. */
    fun main(capture: CaptureState, arm: ArmState): Notification = when {
        capture.status != CaptureStatus.IDLE -> capture(capture, gameAway = arm.gameAway)
        arm.armed != null -> armed(arm.armed)
        else -> watching()
    }

    @SuppressLint("MissingPermission") // checked by canPost()
    fun showMain(capture: CaptureState, arm: ArmState) {
        if (canPost()) manager.notify(ID_MAIN, main(capture, arm))
    }

    private fun ongoing(channel: String): NotificationCompat.Builder = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_stat_jarvis)
        .setOngoing(true)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

    private fun watching(): Notification = ongoing(CHANNEL_WATCHING)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setContentTitle(context.getString(R.string.notif_watching_title))
        .setContentText(context.getString(R.string.notif_watching_text))
        .setContentIntent(openApp())
        .addAction(armAction(R.drawable.ic_action_stop, R.string.action_turn_off, ArmService.ACTION_TURN_OFF))
        .build()

    private fun armed(app: AppTarget): Notification = ongoing(CHANNEL_CAPTURE)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setContentTitle(context.getString(R.string.notif_armed_title))
        .setContentText(context.getString(R.string.notif_armed_text, app.label))
        .setSubText(app.label)
        .setContentIntent(startCapture())
        .addAction(NotificationCompat.Action.Builder(R.drawable.ic_action_resume, context.getString(R.string.action_start), startCapture()).build())
        .addAction(armAction(R.drawable.ic_action_stop, R.string.action_not_now, ArmService.ACTION_NOT_NOW))
        .build()

    private fun capture(state: CaptureState, gameAway: Boolean): Notification {
        val builder = ongoing(CHANNEL_CAPTURE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(controlPanel())
        state.app?.let { builder.setSubText(it.label) }
        val info = state.info
        when (state.status) {
            CaptureStatus.WAITING_FOR_CONSENT -> builder
                .setContentTitle(context.getString(R.string.notif_waiting_title))
                .setContentText(context.getString(R.string.notif_waiting_text))
                .addAction(captureAction(R.drawable.ic_action_stop, R.string.action_stop, CaptureService.ACTION_STOP))
            CaptureStatus.STARTING -> builder
                .setContentTitle(context.getString(R.string.notif_starting_title))
            CaptureStatus.RECORDING -> {
                val details = mutableListOf<String>()
                if (info != null) details += context.getString(R.string.notif_recording_text, state.clipSeconds, info.height, info.fps)
                if (state.contentHidden) details += context.getString(R.string.notif_content_hidden)
                if (state.savingClips > 0) details += context.getString(R.string.notif_saving)
                builder
                    .setContentTitle(context.getString(R.string.notif_recording_title))
                    .setContentText(details.joinToString(" · "))
                    .addAction(captureAction(R.drawable.ic_action_clip, R.string.action_clip, CaptureService.ACTION_CLIP))
                    .addAction(captureAction(R.drawable.ic_action_pause, R.string.action_pause, CaptureService.ACTION_PAUSE))
                    .addAction(captureAction(R.drawable.ic_action_stop, R.string.action_stop, CaptureService.ACTION_STOP))
            }
            CaptureStatus.PAUSED -> builder
                .setContentTitle(context.getString(R.string.notif_paused_title))
                .setContentText(
                    context.getString(
                        if (state.contentHidden || gameAway) R.string.notif_paused_hidden_text else R.string.notif_paused_text,
                    ),
                )
                .addAction(captureAction(R.drawable.ic_action_resume, R.string.action_resume, CaptureService.ACTION_RESUME))
                .addAction(captureAction(R.drawable.ic_action_stop, R.string.action_stop, CaptureService.ACTION_STOP))
            CaptureStatus.STOPPING, CaptureStatus.IDLE -> builder
                .setContentTitle(context.getString(R.string.notif_stopping_title))
        }
        return builder.build()
    }

    /**
     * A clip's result as a notification of its own, only while Jarvis is neither armed nor recording.
     * Otherwise Android (16 and newer) bundles it with the ongoing notification into a group, which
     * hides Start / Clip / Pause / Stop behind an extra tap; the toast and the bubble report the clip then.
     */
    fun showsClipResults(capture: CaptureState, arm: ArmState): Boolean =
        capture.status != CaptureStatus.RECORDING && capture.status != CaptureStatus.PAUSED && arm.armed == null

    /** Removes the last clip's notification, so the ongoing notification stays on its own. */
    fun cancelClipResult() = manager.cancel(ID_CLIP_RESULT)

    @SuppressLint("MissingPermission") // checked by canPost()
    fun clipSaved(clip: SavedClip) {
        if (!canPost()) return
        val notification = NotificationCompat.Builder(context, CHANNEL_CLIPS)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle(context.getString(R.string.notif_clip_saved_title, (clip.durationMs + 500) / 1000))
            .setContentText(clip.displayName)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, REQUEST_VIEW_CLIP, viewClipIntent(clip), IMMUTABLE_UPDATE))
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
        IMMUTABLE_UPDATE,
    )

    /** Android's screen-capture dialog, through Jarvis' invisible capture activity. */
    private fun startCapture(): PendingIntent =
        PendingIntent.getActivity(context, REQUEST_START_CAPTURE, CaptureActivity.intent(context), IMMUTABLE_UPDATE)

    /** The overlay control panel; Jarvis' own screen if it may not draw over other apps. */
    private fun controlPanel(): PendingIntent =
        if (Settings.canDrawOverlays(context)) {
            PendingIntent.getService(
                context,
                REQUEST_PANEL,
                CaptureService.actionIntent(context, CaptureService.ACTION_SHOW_PANEL),
                IMMUTABLE_UPDATE,
            )
        } else {
            openApp()
        }

    private fun captureAction(icon: Int, label: Int, serviceAction: String): NotificationCompat.Action {
        val pending = PendingIntent.getService(
            context,
            serviceAction.hashCode(),
            CaptureService.actionIntent(context, serviceAction),
            IMMUTABLE_UPDATE,
        )
        return NotificationCompat.Action.Builder(icon, context.getString(label), pending).build()
    }

    private fun armAction(icon: Int, label: Int, serviceAction: String): NotificationCompat.Action {
        val pending = PendingIntent.getService(
            context,
            serviceAction.hashCode(),
            ArmService.actionIntent(context, serviceAction),
            IMMUTABLE_UPDATE,
        )
        return NotificationCompat.Action.Builder(icon, context.getString(label), pending).build()
    }

    companion object {
        const val CHANNEL_CAPTURE = "capture"
        const val CHANNEL_WATCHING = "watching"
        const val CHANNEL_CLIPS = "clips"
        const val ID_MAIN = 1
        const val ID_CLIP_RESULT = 2
        private const val REQUEST_OPEN_APP = 1
        private const val REQUEST_VIEW_CLIP = 2
        private const val REQUEST_START_CAPTURE = 3
        private const val REQUEST_PANEL = 4
        private const val IMMUTABLE_UPDATE = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        fun viewClipIntent(clip: SavedClip): Intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(clip.uri.toUri(), "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
