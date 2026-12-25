package io.yonuxos.x11

import kotlin.math.abs

/**
 * Pure Kotlin touch-to-mouse gesture state machine supporting:
 * - 1-finger tap -> left click (button 1)
 * - 2-finger tap -> right click (button 3)
 * - 3-finger tap -> middle click (button 2)
 * - 2-finger vertical/horizontal drag -> scroll wheel delta
 * - Direct touch vs Virtual Trackpad relative pointer movement
 */
class TouchTrackpadMapper(
    var mode: InputMode = InputMode.TRACKPAD,
    private val tapThresholdPx: Float = 18f
) {
    enum class InputMode { DIRECT_TOUCH, TRACKPAD }

    sealed class PointerAction {
        data class Move(val x: Float, val y: Float, val relative: Boolean) : PointerAction()
        data class Click(val button: Int, val x: Float, val y: Float) : PointerAction()
        data class Scroll(val dx: Float, val dy: Float) : PointerAction()
    }

    private var maxPointersDown = 0
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var totalMove = 0f
    private var cursorX = 640f
    private var cursorY = 360f

    fun onDown(x: Float, y: Float, pointerCount: Int) {
        if (pointerCount == 1) {
            maxPointersDown = 1
            downX = x
            downY = y
            lastX = x
            lastY = y
            totalMove = 0f
        } else {
            maxPointersDown = maxOf(maxPointersDown, pointerCount)
        }
    }

    fun onPointerDown(pointerCount: Int) {
        maxPointersDown = maxOf(maxPointersDown, pointerCount)
    }

    fun onMove(x: Float, y: Float, pointerCount: Int): PointerAction? {
        val dx = x - lastX
        val dy = y - lastY
        lastX = x
        lastY = y
        totalMove += abs(dx) + abs(dy)

        if (pointerCount >= 2 && totalMove >= tapThresholdPx) {
            return PointerAction.Scroll(dx, dy)
        }
        return if (mode == InputMode.DIRECT_TOUCH) {
            cursorX = x
            cursorY = y
            PointerAction.Move(x, y, relative = false)
        } else {
            cursorX += dx
            cursorY += dy
            PointerAction.Move(dx, dy, relative = true)
        }
    }

    fun onUp(x: Float, y: Float): PointerAction? {
        val action = if (totalMove < tapThresholdPx) {
            val button = when {
                maxPointersDown >= 3 -> 2 // middle
                maxPointersDown == 2 -> 3 // right
                else -> 1 // left
            }
            val px = if (mode == InputMode.DIRECT_TOUCH) x else cursorX
            val py = if (mode == InputMode.DIRECT_TOUCH) y else cursorY
            PointerAction.Click(button, px, py)
        } else {
            null
        }
        maxPointersDown = 0
        totalMove = 0f
        return action
    }
}
