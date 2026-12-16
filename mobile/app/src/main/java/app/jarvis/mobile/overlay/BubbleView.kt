package app.jarvis.mobile.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.min

/**
 * The floating button. A plain View (no Compose) so the always-on part of the overlay costs next to
 * nothing: it draws a few shapes, and only when its look changes.
 *
 * Tap, long-press and drag are reported to [listener]; the window that holds the view moves it.
 */
@SuppressLint("ViewConstructor")
class BubbleView(context: Context, private val listener: Listener) : View(context) {

    interface Listener {
        fun onTap()
        fun onLongPress()
        fun onDragStart()
        fun onDrag(dx: Int, dy: Int)
        fun onDragEnd()

        /** Any touch: the bubble wakes up from its faded state. */
        fun onTouched()
    }

    enum class Look { ARMED, RECORDING, PAUSED, BUSY, IDLE }

    var look: Look = Look.IDLE
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var saving: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** A thin handle on the screen edge instead of a round bubble (entire-screen recording). */
    var handle: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** Which side the handle hugs. */
    var onLeftEdge: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val path = Path()
    private val rect = RectF()

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var dragging = false
    private var longPressed = false
    private val longPress = Runnable {
        longPressed = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        listener.onLongPress()
    }

    init {
        // Screen readers offer "activate" and "long press" for the bubble (see performClick/performLongClick).
        isClickable = true
        isLongClickable = true
    }

    @SuppressLint("ClickableViewAccessibility") // taps are reported through performClick()
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                listener.onTouched()
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = downRawX
                lastRawY = downRawY
                dragging = false
                longPressed = false
                postDelayed(longPress, longPressMs)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && !longPressed &&
                    (abs(event.rawX - downRawX) > touchSlop || abs(event.rawY - downRawY) > touchSlop)
                ) {
                    dragging = true
                    removeCallbacks(longPress)
                    listener.onDragStart()
                }
                if (dragging) {
                    listener.onDrag((event.rawX - lastRawX).toInt(), (event.rawY - lastRawY).toInt())
                    lastRawX += (event.rawX - lastRawX).toInt()
                    lastRawY += (event.rawY - lastRawY).toInt()
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                when {
                    dragging -> listener.onDragEnd()
                    !longPressed -> performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (dragging) listener.onDragEnd()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        listener.onTap()
        return true
    }

    /** A screen reader's long press (touches go through [onTouchEvent], which never calls this). */
    override fun performLongClick(): Boolean {
        super.performLongClick()
        listener.onLongPress()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (handle) drawHandle(canvas) else drawBubble(canvas)
    }

    private fun drawBubble(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f - stroke.strokeWidth
        fill.color = BACKGROUND
        canvas.drawCircle(cx, cy, radius, fill)
        stroke.color = if (saving) AMBER else RING
        canvas.drawCircle(cx, cy, radius, stroke)
        val r = radius * 0.42f
        when (look) {
            Look.ARMED -> { // "start" triangle
                fill.color = Color.WHITE
                path.reset()
                path.moveTo(cx - r * 0.6f, cy - r)
                path.lineTo(cx + r, cy)
                path.lineTo(cx - r * 0.6f, cy + r)
                path.close()
                canvas.drawPath(path, fill)
            }
            Look.RECORDING -> {
                fill.color = RED
                canvas.drawCircle(cx, cy, r * 0.9f, fill)
            }
            Look.PAUSED -> {
                fill.color = Color.WHITE
                val barWidth = r * 0.55f
                rect.set(cx - r * 0.8f, cy - r, cx - r * 0.8f + barWidth, cy + r)
                canvas.drawRoundRect(rect, barWidth / 3, barWidth / 3, fill)
                rect.set(cx + r * 0.8f - barWidth, cy - r, cx + r * 0.8f, cy + r)
                canvas.drawRoundRect(rect, barWidth / 3, barWidth / 3, fill)
            }
            Look.BUSY -> {
                fill.color = AMBER
                canvas.drawCircle(cx, cy, r * 0.6f, fill)
            }
            Look.IDLE -> {
                fill.color = DIM_WHITE
                canvas.drawCircle(cx, cy, r * 0.45f, fill)
            }
        }
    }

    private fun drawHandle(canvas: Canvas) {
        val barWidth = 5f * density
        val inset = 3f * density
        val left = if (onLeftEdge) inset else width - inset - barWidth
        rect.set(left, inset, left + barWidth, height - inset)
        fill.color = when {
            saving -> AMBER
            look == Look.RECORDING -> RED
            else -> DIM_WHITE
        }
        canvas.drawRoundRect(rect, barWidth / 2, barWidth / 2, fill)
    }

    private companion object {
        val BACKGROUND = Color.argb(230, 24, 24, 28)
        val RING = Color.argb(220, 255, 255, 255)
        val DIM_WHITE = Color.argb(170, 255, 255, 255)
        val RED = Color.rgb(255, 59, 48)
        val AMBER = Color.rgb(255, 193, 7)
    }
}
