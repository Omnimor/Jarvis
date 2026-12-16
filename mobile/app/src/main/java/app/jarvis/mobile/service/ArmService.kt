package app.jarvis.mobile.service

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.jarvis.mobile.AppGraph
import app.jarvis.mobile.JLog
import app.jarvis.mobile.TestHooks
import app.jarvis.mobile.capture.CaptureActivity
import app.jarvis.mobile.detection.ForegroundAppMonitor
import app.jarvis.mobile.detection.GameRules
import app.jarvis.mobile.graph
import app.jarvis.mobile.settings.AppMode
import app.jarvis.mobile.settings.CaptureMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Watches for games while "Start with games" is on: a foreground service (type `specialUse`, which
 * Android still allows to start after a reboot) with a quiet "Watching for games" notification.
 *
 * - Looks at the app in front through Usage access, every few seconds while the screen is on and never
 *   while it is off ([ArmController.pollIntervalMs]); Android offers no event for this.
 * - When a game is in front, Jarvis is "armed": the bubble appears and the notification turns into
 *   "Armed: tap to start". Starting the capture itself needs a tap (Android asks the user every time).
 * - While capturing for a game, it pauses and then stops the capture once the game has left the front
 *   (see [ArmController]).
 */
class ArmService : Service(), ArmController.Effects {

    private lateinit var graph: AppGraph
    private lateinit var monitor: ForegroundAppMonitor
    private lateinit var controller: ArmController
    private val main = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val monitorNeedsReset = AtomicBoolean(false)
    private val gameCache = ConcurrentHashMap<String, Boolean>()
    private var timer: Job? = null
    private var inForeground = false
    private var screenOn = true
    private var receiverRegistered = false

    private val refreshNotification = Runnable { postNotification() }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> screenOn = false
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> if (!screenOn) {
                    screenOn = true
                    monitorNeedsReset.set(true) // events while the screen was off are not needed
                }
                Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED, Intent.ACTION_PACKAGE_CHANGED -> gameCache.clear()
            }
            wake.trySend(Unit)
        }
    }

    override fun onCreate() {
        super.onCreate()
        graph = applicationContext.graph
        monitor = ForegroundAppMonitor(this)
        controller = ArmController(
            effects = this,
            shouldArm = ::shouldArm,
            isTransient = { GameRules.isTransient(it, packageName) },
            leaveGraceMs = TestHooks.leaveGraceMs ?: ArmController.LEAVE_GRACE_MS,
        )
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        if (!goForeground()) return
        graph.armState.update { it.copy(watching = true, usageAccess = ForegroundAppMonitor.hasAccess(this)) }
        registerReceivers()
        observe()
        JLog.i("Watching for games")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_NOT_NOW -> controller.onNotNow(now())
            ACTION_TURN_OFF -> {
                JLog.i("Watching for games turned off from the notification")
                graph.scope.launch { graph.settings.update { it.copy(autoArm = false) } }
                stop()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        scope.cancel()
        if (receiverRegistered) unregisterReceiver(screenReceiver)
        receiverRegistered = false
        graph.armState.update { ArmState(usageAccess = it.usageAccess) }
        JLog.i("Stopped watching for games")
        super.onDestroy()
    }

    // ------------------------------------------------------------------ what Jarvis watches

    private fun observe() {
        // The capture's state: pause, resume or stop it when the game leaves; check the front right away.
        scope.launch {
            graph.captureState
                .map { ArmController.Capture(it.status, it.app?.packageName, it.contentHidden) }
                .distinctUntilChanged()
                .collect {
                    controller.onCapture(it, now())
                    if (it.status == CaptureStatus.IDLE && graph.armState.value.gameAway) graph.armState.update { s -> s.copy(gameAway = false) }
                    wake.trySend(Unit)
                }
        }
        // App rules and settings.
        scope.launch {
            graph.settings.current
                .map { Triple(it.autoArm, it.askConsentOnGameOpen, it.appRules) }
                .distinctUntilChanged()
                .collect { (autoArm, askConsent, _) ->
                    if (!autoArm) {
                        stop()
                        return@collect
                    }
                    controller.askConsentOnOpen = askConsent
                    controller.onRulesChanged(now())
                    wake.trySend(Unit)
                }
        }
        // The shared notification, while the capture service is not the one showing it.
        scope.launch {
            combine(graph.captureState, graph.armState) { capture, arm -> (capture.status == CaptureStatus.IDLE) to arm.armed }
                .distinctUntilChanged()
                .collect { (captureIdle, _) -> if (captureIdle) postNotification() }
        }
        scope.launch { pollLoop() }
    }

    private suspend fun pollLoop() {
        while (scope.isActive) {
            val capture = graph.captureState.value
            val appOnly = Build.VERSION.SDK_INT >= 34 && capture.mode == CaptureMode.ONE_APP
            val interval = ArmController.pollIntervalMs(
                screenOn = screenOn,
                armed = controller.armed != null,
                capture = ArmController.Capture(capture.status, capture.app?.packageName, capture.contentHidden),
                appOnlyCapture = appOnly,
                gameVisibilityKnown = controller.gameVisibilityKnown,
            )
            if (interval != null) {
                val access = ForegroundAppMonitor.hasAccess(this)
                if (access != graph.armState.value.usageAccess) graph.armState.update { it.copy(usageAccess = access) }
                if (!access) {
                    JLog.w("Usage access was taken away; Jarvis can no longer see which app is in front")
                    stop()
                    return
                }
                val reset = monitorNeedsReset.getAndSet(false)
                val front = withContext(Dispatchers.IO) {
                    if (reset) monitor.reset()
                    monitor.poll()
                }
                controller.onForeground(front, now())
                if (graph.armState.value.foreground != controller.foreground) {
                    graph.armState.update { it.copy(foreground = controller.foreground) }
                }
            }
            withTimeoutOrNull(interval ?: Long.MAX_VALUE) { wake.receive() }
        }
    }

    private fun shouldArm(packageName: String): Boolean {
        val rule = graph.settings.current.value.ruleFor(packageName)
        val isGame = rule.mode == AppMode.AUTO && gameCache.getOrPut(packageName) { graph.apps.isGame(packageName) }
        return GameRules.shouldArm(rule, isGame)
    }

    // ------------------------------------------------------------------ ArmController.Effects

    override fun setArmed(packageName: String?) {
        val target = packageName?.let { AppTarget(it, graph.apps.label(it)) }
        val keepBubble = graph.settings.current.value.keepBubbleAfterGame
        // The "tap to start" notification must stay on its own (see NotificationController.showsClipResults).
        if (target != null) graph.notifications.cancelClipResult()
        graph.armState.update { it.copy(armed = target, bubbleKept = if (target != null) keepBubble else it.bubbleKept) }
        JLog.i(if (target != null) "Armed for ${target.label} (${target.packageName})" else "Not armed")
    }

    override fun showConsent(packageName: String) {
        // Android lets an app open a screen from the background only if it may draw over other apps.
        if (!Settings.canDrawOverlays(this)) {
            JLog.w("Cannot ask for capture right away without the \"display over other apps\" permission")
            return
        }
        try {
            startActivity(CaptureActivity.intent(this))
        } catch (e: Exception) {
            JLog.w("Could not show Android's screen-capture dialog", e)
        }
    }

    override fun pauseCapture() {
        JLog.i("Game left the front: buffer paused")
        graph.armState.update { it.copy(gameAway = true) }
        graph.engine?.pause()
    }

    override fun resumeCapture() {
        JLog.i("Game back in front: buffer resumed")
        graph.armState.update { it.copy(gameAway = false) }
        graph.engine?.resume()
    }

    override fun stopCapture() {
        JLog.i("Game stayed away: stopping the capture")
        try {
            startService(CaptureService.actionIntent(this, CaptureService.ACTION_STOP))
        } catch (e: IllegalStateException) {
            graph.engine?.stop()
        }
    }

    override fun setTimer(delayMs: Long?) {
        timer?.cancel()
        timer = delayMs?.let {
            scope.launch {
                delay(it)
                controller.onTimer(now())
            }
        }
    }

    // ------------------------------------------------------------------ plumbing

    private fun now(): Long = SystemClock.elapsedRealtime()

    private fun goForeground(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(
            this, NotificationController.ID_MAIN, graph.notifications.main(graph.captureState.value, graph.armState.value), type,
        )
        inForeground = true
        // Android posts the startForeground() notification later, from its own thread; make sure the current
        // one wins (see CaptureService).
        main.postDelayed(refreshNotification, NOTIFICATION_REFRESH_MS)
        main.postDelayed(refreshNotification, NOTIFICATION_REFRESH_MS * 3)
        true
    } catch (e: Exception) {
        JLog.e("Android did not let Jarvis watch for games in the background", e)
        stopSelf()
        false
    }

    private fun postNotification() {
        // While capturing, the capture service shows the notification.
        if (inForeground && graph.captureState.value.status == CaptureStatus.IDLE) {
            graph.notifications.showMain(graph.captureState.value, graph.armState.value)
        }
    }

    private fun registerReceivers() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        val packages = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(this, screenReceiver, packages, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private fun stop() {
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        stopSelf()
    }

    companion object {
        const val ACTION_NOT_NOW = "app.jarvis.mobile.action.NOT_NOW"
        const val ACTION_TURN_OFF = "app.jarvis.mobile.action.TURN_OFF"
        private const val NOTIFICATION_REFRESH_MS = 1_000L

        fun actionIntent(context: Context, action: String): Intent = Intent(context, ArmService::class.java).setAction(action)

        /** Starts watching for games (no-op if already running). */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, ArmService::class.java))
            true
        } catch (e: Exception) { // e.g. ForegroundServiceStartNotAllowedException from the background
            JLog.w("Could not start watching for games", e)
            false
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ArmService::class.java))
        }
    }
}
