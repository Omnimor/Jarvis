package app.jarvis.mobile.overlay

import app.jarvis.mobile.settings.BubbleEdge
import kotlin.math.roundToInt

/**
 * Where the bubble sits. Its position is stored as an edge plus a fraction of the usable height, so it
 * stays in the same place relative to the screen when the screen rotates or the game changes size.
 */
object BubbleGeometry {

    /** The part of the screen the bubble may cover (screen minus status bar, cut-outs and the like). */
    data class Area(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    data class Position(val x: Int, val y: Int)

    /** Top-left corner of a bubble [width]×[height] resting on [edge] at [fraction] of the height. */
    fun place(area: Area, width: Int, height: Int, edge: BubbleEdge, fraction: Float, margin: Int): Position {
        val x = when (edge) {
            BubbleEdge.LEFT -> area.left + margin
            BubbleEdge.RIGHT -> area.right - width - margin
        }
        val travel = (area.height - height).coerceAtLeast(0)
        val y = area.top + (travel * fraction.coerceIn(0f, 1f)).roundToInt()
        return Position(x.coerceAtLeast(area.left), y)
    }

    /** Where a bubble dropped with its top-left corner at ([x], [y]) snaps to: the nearer edge. */
    fun snap(area: Area, width: Int, height: Int, x: Int, y: Int): Pair<BubbleEdge, Float> {
        val centerX = x + width / 2
        val edge = if (centerX < area.left + area.width / 2) BubbleEdge.LEFT else BubbleEdge.RIGHT
        val travel = area.height - height
        val fraction = if (travel <= 0) 0f else ((y - area.top).toFloat() / travel).coerceIn(0f, 1f)
        return edge to fraction
    }

    /** Keeps a dragged bubble on screen. */
    fun clamp(area: Area, width: Int, height: Int, x: Int, y: Int): Position = Position(
        x.coerceIn(area.left, (area.right - width).coerceAtLeast(area.left)),
        y.coerceIn(area.top, (area.bottom - height).coerceAtLeast(area.top)),
    )
}
