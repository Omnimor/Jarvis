package app.jarvis.mobile.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.jarvis.mobile.AppGraph
import app.jarvis.mobile.JLog
import app.jarvis.mobile.R
import app.jarvis.mobile.buffer.TriggerSource
import app.jarvis.mobile.capture.CaptureActivity
import app.jarvis.mobile.capture.CaptureEngine
import app.jarvis.mobile.service.ArmService
import app.jarvis.mobile.service.ArmState
import app.jarvis.mobile.service.CaptureService
import app.jarvis.mobile.service.CaptureState
import app.jarvis.mobile.service.CaptureStatus
import app.jarvis.mobile.service.NotificationController
import app.jarvis.mobile.settings.BubbleEdge
import app.jarvis.mobile.settings.BubbleSettings
import app.jarvis.mobile.settings.CaptureMode
import app.jarvis.mobile.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The windows Jarvis draws over other apps: the bubble, and the control panel it opens.
 *
 * The bubble follows the app's state: it shows while Jarvis is armed for a game or capturing, with a
 * look for each state, and as a thin edge handle while recording the entire screen (in one-app
 * captures Android leaves it out of the video anyway). Everything here runs on the main thread.
 */
class OverlayController(private val appContext: Context, private val graph: AppGraph) {

    /** What the bubble shows; null hides it. */
    data class BubbleModel(
        val look: BubbleView.Look,
        val saving: Boolean,
        val handle: Boolean,
        val settings: BubbleSettings,
    )

    private val main = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope? = null
    private var model: BubbleModel? = null
    private var bubble: BubbleWindow? = null
    private var panel: PanelWindow? = null

    /** A context for windows of type "application overlay" on the main screen (Android 11+ wants one). */
    private val windowContext: Context by lazy {
        if (Build.VERSION.SDK_INT >= 30) {
            val display = appContext.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            appContext.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else {
            appContext
        }
    }
    private val windowManager: WindowManager by lazy { windowContext.getSystemService(WindowManager::class.java) }

    /** Starts following the app's state. Called once, when the app starts. */
    fun start() = main.post {
        if (scope != null) return@post
        val scope = MainScope().also { scope = it }
        scope.launch {
            combine(graph.captureState, graph.armState, graph.settings.current) { capture, arm, settings ->
                bubbleModel(capture, arm, settings.bubble)
            }
                .distinctUntilChanged()
                .collect {
                    model = it
                    applyBubble()
                }
        }
        windowContext.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                bubble?.place() // rotation: same edge and height fraction on the new screen
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
    }

    /** Shows or hides the bubble again, e.g. after the "display over other apps" permission changed. */
    fun refresh() = main.post { applyBubble() }

    fun showPanel() = main.post {
        if (!canDraw()) {
            openJarvis()
            return@post
        }
        if (panel == null) panel = PanelWindow().also { it.show() }
    }

    fun hidePanel() = main.post {
        panel?.dismiss()
        panel = null
    }

    @VisibleForTesting
    fun bubbleLook(): BubbleView.Look? = bubble?.takeIf { it.attached }?.view?.look

    @VisibleForTesting
    fun isPanelShowing(): Boolean = panel != null

    @VisibleForTesting
    fun tapBubble() = main.post { bubble?.onTap() }

    @VisibleForTesting
    fun longPressBubble() = main.post { bubble?.onLongPress() }

    private fun canDraw(): Boolean = Settings.canDrawOverlays(appContext)

    private fun applyBubble() {
        val model = model
        if (model == null || !canDraw()) {
            bubble?.remove()
            bubble = null
            if (model == null) hidePanel()
            return
        }
        (bubble ?: BubbleWindow().also { bubble = it }).show(model)
    }

    // ------------------------------------------------------------------ actions

    private fun startCapture() {
        try {
            appContext.startActivity(CaptureActivity.intent(appContext))
        } catch (e: Exception) {
            JLog.w("Could not open Android's screen-capture dialog", e)
            toast("Open Jarvis to start recording.")
        }
    }

    private fun clip(source: TriggerSource) {
        when (val answer = graph.requestClip(source)) {
            CaptureEngine.ClipAnswer.Accepted -> toast("Saving clip…")
            is CaptureEngine.ClipAnswer.Rejected -> toast(answer.message)
        }
    }

    private fun setClipLength(seconds: Int) {
        val app = graph.captureState.value.app ?: graph.armState.value.armed
        if (graph.captureState.value.status != CaptureStatus.IDLE) {
            graph.captureState.update { it.copy(clipSeconds = seconds) }
        }
        graph.scope.launch {
            graph.settings.update { settings ->
                if (app == null) {
                    settings.copy(clipSeconds = seconds)
                } else {
                    // Remembered for this game.
                    val rule = settings.ruleFor(app.packageName)
                    settings.copy(appRules = settings.appRules + (app.packageName to rule.copy(clipSeconds = seconds)))
                }
            }
        }
    }

    private fun openLastClip() {
        val clip = graph.captureState.value.lastClip ?: return
        try {
            appContext.startActivity(NotificationController.viewClipIntent(clip))
        } catch (e: Exception) {
            toast("No app to play videos is installed.")
        }
    }

    private fun openJarvis() {
        appContext.startActivity(
            Intent(appContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    private fun hideBubble() {
        graph.scope.launch { graph.settings.update { it.copy(bubble = it.bubble.copy(enabled = false)) } }
        graph.armState.update { it.copy(bubbleKept = false) }
        toast("Bubble off. Use the notification, or turn the bubble back on in Jarvis.")
    }

    private fun startService(action: String) {
        try {
            appContext.startService(CaptureService.actionIntent(appContext, action))
        } catch (e: IllegalStateException) {
            JLog.w("Capture service not reachable for $action", e)
        }
    }

    private fun toast(text: String) = Toast.makeText(appContext, text, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ the bubble window

    @SuppressLint("RtlHardcoded") // the bubble's position is in absolute screen coordinates
    private inner class BubbleWindow : BubbleView.Listener {
        val view = BubbleView(windowContext, this)
        var attached = false
        private var current: BubbleModel? = null
        private var dragging = false
        private var snapping: ValueAnimator? = null
        private val density = windowContext.resources.displayMetrics.density
        private val fade = Runnable {
            current?.let { view.animate().alpha(it.settings.idleOpacity).setDuration(FADE_MS).start() }
        }
        private val params = WindowManager.LayoutParams(
            0,
            0,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT // absolute screen coordinates, also in right-to-left languages
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = "Jarvis bubble"
        }

        fun show(model: BubbleModel) {
            val previous = current
            current = model
            view.look = model.look
            view.saving = model.saving
            view.handle = model.handle
            view.onLeftEdge = model.settings.edge == BubbleEdge.LEFT
            view.contentDescription = appContext.getString(
                when (model.look) {
                    BubbleView.Look.ARMED -> R.string.bubble_armed
                    BubbleView.Look.RECORDING, BubbleView.Look.PAUSED -> R.string.bubble_recording
                    else -> R.string.bubble_idle
                },
            )
            val (width, height) = size(model)
            params.width = width
            params.height = height
            if (!dragging && snapping == null) place(apply = false)
            if (!attached) {
                try {
                    windowManager.addView(view, params)
                    attached = true
                } catch (e: Exception) { // permission taken away in the meantime, ...
                    JLog.w("Could not show the bubble", e)
                    return
                }
            } else {
                windowManager.updateViewLayout(view, params)
            }
            if (previous == null || previous.look != model.look || previous.handle != model.handle) wake()
        }

        fun remove() {
            snapping?.cancel()
            view.removeCallbacks(fade)
            if (attached) {
                try {
                    windowManager.removeViewImmediate(view)
                } catch (e: IllegalArgumentException) {
                    JLog.w("The bubble was already gone", e)
                }
            }
            attached = false
        }

        /** Puts the bubble at its stored edge and height. */
        fun place(apply: Boolean = true) {
            val model = current ?: return
            val position = BubbleGeometry.place(area(), params.width, params.height, model.settings.edge, model.settings.verticalFraction, margin())
            params.x = position.x
            params.y = position.y
            if (apply && attached) windowManager.updateViewLayout(view, params)
        }

        private fun size(model: BubbleModel): Pair<Int, Int> {
            val diameter = (model.settings.sizeDp * density).toInt()
            return if (model.handle) (HANDLE_WIDTH_DP * density).toInt() to (diameter * 1.4f).toInt() else diameter to diameter
        }

        private fun margin(): Int = if (current?.handle == true) 0 else (EDGE_MARGIN_DP * density).toInt()

        private fun wake() {
            val model = current ?: return
            view.animate().cancel()
            view.alpha = 1f
            view.removeCallbacks(fade)
            view.postDelayed(fade, model.settings.fadeAfterSeconds * 1000L)
        }

        // BubbleView.Listener

        override fun onTouched() = wake()

        override fun onTap() {
            when (current?.look) {
                BubbleView.Look.ARMED -> startCapture()
                null -> Unit
                else -> showPanel()
            }
        }

        override fun onLongPress() {
            when (current?.look) {
                BubbleView.Look.RECORDING, BubbleView.Look.PAUSED -> clip(TriggerSource.BUBBLE)
                null -> Unit
                else -> showPanel()
            }
        }

        override fun onDragStart() {
            dragging = true
            snapping?.cancel()
            snapping = null
        }

        override fun onDrag(dx: Int, dy: Int) {
            val position = BubbleGeometry.clamp(area(), params.width, params.height, params.x + dx, params.y + dy)
            params.x = position.x
            params.y = position.y
            if (attached) windowManager.updateViewLayout(view, params)
        }

        override fun onDragEnd() {
            dragging = false
            val area = area()
            val (edge, fraction) = BubbleGeometry.snap(area, params.width, params.height, params.x, params.y)
            val target = BubbleGeometry.place(area, params.width, params.height, edge, fraction, margin())
            view.onLeftEdge = edge == BubbleEdge.LEFT
            snapping = ValueAnimator.ofInt(params.x, target.x).apply {
                duration = SNAP_MS
                addUpdateListener {
                    params.x = it.animatedValue as Int
                    if (attached) windowManager.updateViewLayout(view, params)
                }
                start()
            }
            main.postDelayed({ snapping = null }, SNAP_MS + 20)
            graph.scope.launch {
                graph.settings.update { it.copy(bubble = it.bubble.copy(edge = edge, verticalFraction = fraction)) }
            }
        }

        /** The part of the screen the bubble may cover. */
        private fun area(): BubbleGeometry.Area {
            if (Build.VERSION.SDK_INT >= 30) {
                val metrics = windowManager.currentWindowMetrics
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                val bounds = metrics.bounds
                return BubbleGeometry.Area(
                    bounds.left + insets.left,
                    bounds.top + insets.top,
                    bounds.right - insets.right,
                    bounds.bottom - insets.bottom,
                )
            }
            val size = Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(size)
            val bar = (STATUS_BAR_DP * density).toInt()
            return BubbleGeometry.Area(0, bar, size.x, size.y - bar)
        }
    }

    // ------------------------------------------------------------------ the control panel window

    private inner class PanelWindow {
        private val owner = OverlayOwner()
        private val themed = ContextThemeWrapper(windowContext, R.style.Theme_Jarvis)
        private val autoClose = Runnable { hidePanel() }
        private val root = object : FrameLayout(themed) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    hidePanel()
                    return true
                }
                keepOpen()
                return super.dispatchTouchEvent(event)
            }
        }
        private val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
            title = "Jarvis control panel"
        }

        fun show() {
            owner.attachTo(root)
            val compose = ComposeView(themed).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setContent {
                    val capture by graph.captureState.collectAsStateWithLifecycle()
                    val arm by graph.armState.collectAsStateWithLifecycle()
                    val settings by graph.settings.current.collectAsStateWithLifecycle()
                    val app = capture.app ?: arm.armed
                    val clipSeconds = if (capture.status != CaptureStatus.IDLE) {
                        capture.clipSeconds
                    } else {
                        settings.forApp(app?.packageName).clipSeconds
                    }
                    ControlPanel(capture, arm, clipSeconds, actions)
                }
            }
            root.addView(compose)
            try {
                windowManager.addView(root, params)
            } catch (e: Exception) {
                JLog.w("Could not show the control panel", e)
                owner.destroy()
                panel = null
                return
            }
            keepOpen()
        }

        fun dismiss() {
            root.removeCallbacks(autoClose)
            try {
                windowManager.removeViewImmediate(root)
            } catch (e: IllegalArgumentException) {
                JLog.w("The control panel was already gone", e)
            }
            owner.destroy()
        }

        private fun keepOpen() {
            root.removeCallbacks(autoClose)
            root.postDelayed(autoClose, PANEL_TIMEOUT_MS)
        }

        private val actions = PanelActions(
            close = { hidePanel() },
            start = {
                hidePanel()
                startCapture()
            },
            notNow = {
                hidePanel()
                try {
                    appContext.startService(ArmService.actionIntent(appContext, ArmService.ACTION_NOT_NOW))
                } catch (e: IllegalStateException) {
                    JLog.w("Arming service not reachable", e)
                }
            },
            clip = {
                hidePanel()
                clip(TriggerSource.PANEL)
            },
            pause = { graph.engine?.pause() },
            resume = { graph.engine?.resume() },
            stop = {
                hidePanel()
                startService(CaptureService.ACTION_STOP)
            },
            clipLength = ::setClipLength,
            openLastClip = {
                hidePanel()
                openLastClip()
            },
            openJarvis = {
                hidePanel()
                openJarvis()
            },
            hideBubble = {
                hidePanel()
                hideBubble()
            },
        )
    }

    companion object {
        private const val FADE_MS = 400L
        private const val SNAP_MS = 180L
        private const val PANEL_TIMEOUT_MS = 12_000L
        private const val EDGE_MARGIN_DP = 6
        private const val HANDLE_WIDTH_DP = 14
        private const val STATUS_BAR_DP = 24

        /** What the bubble shows for the app's state; null: no bubble. */
        fun bubbleModel(
            capture: CaptureState,
            arm: ArmState,
            bubble: BubbleSettings,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): BubbleModel? {
            if (!bubble.enabled) return null
            val look = when (capture.status) {
                CaptureStatus.RECORDING -> BubbleView.Look.RECORDING
                CaptureStatus.PAUSED -> BubbleView.Look.PAUSED
                CaptureStatus.WAITING_FOR_CONSENT, CaptureStatus.STARTING, CaptureStatus.STOPPING -> BubbleView.Look.BUSY
                CaptureStatus.IDLE -> when {
                    arm.armed != null -> BubbleView.Look.ARMED
                    arm.watching && arm.bubbleKept -> BubbleView.Look.IDLE
                    else -> return null
                }
            }
            // Recording the entire screen (the only choice before Android 14): the bubble would be in the
            // video, so it shrinks to a thin handle on the edge.
            val wholeScreen = capture.mode == CaptureMode.ENTIRE_SCREEN || sdkInt < 34
            val handle = wholeScreen && (look == BubbleView.Look.RECORDING || look == BubbleView.Look.PAUSED)
            return BubbleModel(look, capture.savingClips > 0, handle, bubble)
        }

    }
}
