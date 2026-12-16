package com.otypeo.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen transparent canvas that draws the outer ring (letters / symbols /
 * digits / menu) and the inner ring (Chinese candidates) around the cursor.
 */
class RingKeyboardView(context: Context) : View(context) {

    val controller = RingController()

    /** Executed when a ring press produces edit commands for the InputConnection. */
    var onCommand: ((List<Command>) -> Unit)? = null

    /** Fired after any action that may have changed persisted settings. */
    var onSettingsChanged: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gooPath = Path()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    // Cursor position in screen pixels (as delivered by CursorAnchorInfo).
    private var cursorScreenX = Float.NaN
    private var cursorScreenY = Float.NaN

    // Geometry in view-local pixels.
    private var cx = 0f
    private var cy = 0f
    private var outerR = 0f
    private var innerR = 0f
    private var centerR = 0f
    private val loc = IntArray(2)

    // Selection bounce animation.
    private var bounceStart = 0L
    private var bounceInner = false
    private var bounceIndex = -1
    private val bounceDuration = 150L

    // Selection morph animation: the oversized bubble glides to the new slot,
    // the old one shrinks back. Tracked separately for the outer and inner ring.
    private var outerMorphFrom = 0
    private var outerMorphTo = -1
    private var outerMorphStart = 0L
    private var innerMorphFrom = 0
    private var innerMorphTo = -1
    private var innerMorphStart = 0L
    private var innerMorphPage = -1

    // Gooey liquid dial (letters page): continuous unwrapped selection position driven by
    // an under-damped spring, so bubbles glide, stretch and connect like viscous droplets.
    private var letterDialReady = false
    private var letterTargetSel = -1
    private var letterTargetPos = 0f
    private var letterDisplayPos = 0f
    private var letterVel = 0f
    private var letterAnimTime = 0L
    private var letterMotion = 0f // 0..1 how actively the dial is moving (for goo bridges)
    private val gooBubbles = Array(12) { GooBubble() }

    private class GooBubble {
        var itemIndex = 0
        var x = 0f
        var y = 0f
        var radius = 0f
        var fill = 0
        var accentFill = 0
        var textColor = 0
        var opacity = 1f
        var labelAlpha = 1f
        var accent = 0f
        var bounce = 0f
    }
    private val morphDuration = 170L

    // Rotary-style touch drag state. The choice is confirmed on finger-up,
    // never on touch-down.
    private var touchActive = false
    private var touchInner = false
    private var touchPointerId = -1
    // Centre-circle tap menu: four petals pop out up/down/left/right; sliding
// onto a petal and releasing on it invokes that petal's action.
    private var centerMenuOpen = false
    private var centerMenuTarget = -1
    private var centerLongPressFired = false
    /** uptimeMillis when the long-press-to-hide countdown started; 0 = not counting. */
    private var centerLongPressStart = 0L
    private val centerLongPressDurationMs = 3000L
    /** Long-pressing the centre circle without sliding to a petal hides the keyboard. */
    private val centerLongPressRunnable = Runnable {
        if (!centerMenuOpen || centerMenuTarget >= 0) return@Runnable
        centerLongPressFired = true
        centerLongPressStart = 0L
        centerMenuOpen = false
        centerMenuTarget = -1
        touchPointerId = -1
        onConfirmed()
        dispatch(listOf(Command.Hide))
        postInvalidateOnAnimation()
    }
    private var prevHatAngle = -1f

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.TRANSPARENT)
        setWillNotDraw(false)
    }

    /** Notifies the service when the overlay window gains or loses focus. */
    var onWindowFocus: ((Boolean) -> Unit)? = null

    /** Asks the service to hide the keyboard (hardware BACK on the overlay). */
    var onBackRequested: (() -> Unit)? = null

    // ------------------------------------------------------------------ public API

    fun setCursorOnScreen(x: Float, y: Float) {
        if (x.isNaN() || y.isNaN()) return
        if (cursorScreenX.isNaN() || hypot(x - cursorScreenX, y - cursorScreenY) > 0.5f) {
            cursorScreenX = x
            cursorScreenY = y
            invalidate()
        }
    }

    fun clearCursor() {
        cursorScreenX = Float.NaN
        cursorScreenY = Float.NaN
        invalidate()
    }

    /** Region of the screen where touches belong to the keyboard (the ring only). */
    fun touchableRect(): RectF {
        if (width > 0 && height > 0) updateGeometry()
        val r = outerR + dp(RING_EXTENT_DP)
        return RectF(cx - r, cy - r, cx + r, cy + r)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) requestFocus()
        onWindowFocus?.invoke(hasWindowFocus)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event?.repeatCount == 0) {
            onBackRequested?.invoke()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ input: keys

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (handleKeyEvent(event)) return true
        if (event.action == KeyEvent.ACTION_UP && GamepadKeyMapper.isRingKey(event.keyCode)) return true
        return super.dispatchKeyEvent(event)
    }

    /** Returns true when [event] was consumed by the ring keyboard. */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        val mapped = GamepadKeyMapper.map(event.keyCode, event.action, event.repeatCount) ?: return false
        when (mapped) {
            is PadAction.RotateOuter -> {
                if (controller.rotateOuter(mapped.delta)) onNavigated(inner = false)
            }

            is PadAction.PageInner -> {
                if (controller.innerVisible) {
                    if (controller.pageInner(mapped.delta)) onNavigated(inner = true)
                } else if (controller.rotateOuter(mapped.delta)) {
                    onNavigated(inner = false)
                }
            }

            is PadAction.RotateInner -> {
                if (controller.innerVisible) {
                    if (controller.rotateInner(mapped.delta)) onNavigated(inner = true)
                } else if (controller.rotateOuter(mapped.delta)) {
                    onNavigated(inner = false)
                }
            }

            PadAction.ConfirmOuter -> confirmOuter()
            PadAction.ConfirmInner -> confirmInner()

            PadAction.Backspace -> {
                val commands = controller.backspace()
                onConfirmed()
                dispatch(commands)
                invalidate()
            }

            PadAction.Space -> {
                // While candidates are showing, X commits the selected candidate;
                // otherwise it commits a plain space.
                val commands = if (controller.innerVisible) {
                    controller.pressInner()
                } else {
                    listOf(Command.Commit(" "))
                }
                if (commands.isNotEmpty()) {
                    onConfirmed()
                    dispatch(commands)
                    invalidate()
                }
            }

            PadAction.Enter -> {
                onConfirmed()
                dispatch(listOf(Command.Enter))
            }
        }
        return true
    }

    // ------------------------------------------------------------------ input: joystick

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val src = event.source
        val joystickLike = (src and InputDevice.SOURCE_CLASS_JOYSTICK) == InputDevice.SOURCE_CLASS_JOYSTICK ||
            src == InputDevice.SOURCE_GAMEPAD ||
            src == InputDevice.SOURCE_JOYSTICK
        if (event.action == MotionEvent.ACTION_MOVE && joystickLike) {
            handleJoystick(event)
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun deadzone(): Float = when (controller.sensitivity) {
        1 -> 0.55f
        2 -> 0.42f
        else -> 0.30f
    }

    private fun handleJoystick(event: MotionEvent) {
        val dead = deadzone()

        // Left stick -> outer ring (absolute direction).
        val lx = event.getAxisValue(MotionEvent.AXIS_X)
        val ly = event.getAxisValue(MotionEvent.AXIS_Y)
        if (hypot(lx, ly) >= dead) {
            val angle = Math.toDegrees(atan2(ly.toDouble(), lx.toDouble())).toFloat()
            if (controller.pointOuter(angle)) onNavigated(inner = false)
        }

        // Right stick -> inner candidate ring (absolute direction).
        var rx = event.getAxisValue(MotionEvent.AXIS_Z)
        var ry = event.getAxisValue(MotionEvent.AXIS_RZ)
        if (hypot(rx, ry) < 0.01f) {
            rx = event.getAxisValue(MotionEvent.AXIS_RX)
            ry = event.getAxisValue(MotionEvent.AXIS_RY)
        }
        if (controller.innerVisible && hypot(rx, ry) >= dead) {
            val angle = Math.toDegrees(atan2(ry.toDouble(), rx.toDouble())).toFloat()
            if (controller.pointInner(angle)) onNavigated(inner = true)
        }

        // D-pad hat axes: point the outer ring in the pushed direction, once per change.
        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val hatAngle = if (abs(hx) > 0.5f || abs(hy) > 0.5f) {
            Math.toDegrees(atan2(hy.toDouble(), hx.toDouble())).toFloat()
        } else {
            -1f
        }
        if (hatAngle != prevHatAngle) {
            prevHatAngle = hatAngle
            if (hatAngle >= 0f) {
                if (controller.pointOuter(hatAngle)) onNavigated(inner = false)
            }
        }
    }

    // ------------------------------------------------------------------ input: touch (fallback)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width == 0 || height == 0) return false
        updateGeometry()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.x
                val y = event.y
                val r = hypot(x - cx, y - cy)
                // Touching the centre circle opens the four-petal menu (letters page only).
                if (controller.page == Page.LETTERS && r < centerR) {
                    centerMenuOpen = true
                    centerMenuTarget = -1
                    centerLongPressFired = false
                    touchActive = false
                    touchPointerId = event.getPointerId(0)
                    removeCallbacks(centerLongPressRunnable)
                    centerLongPressStart = SystemClock.uptimeMillis()
                    postDelayed(centerLongPressRunnable, centerLongPressDurationMs)
                    postInvalidateOnAnimation()
                    return true
                }
                val maxR = outerR + dp(RING_EXTENT_DP)
                if (r > maxR || r < centerR * 0.85f) return false
                val boundary = if (controller.innerVisible) {
                    (innerR + outerR) * 0.55f
                } else {
                    outerR * 0.82f
                }
                touchInner = controller.innerVisible && r < boundary
                touchActive = true
                touchPointerId = event.getPointerId(0)
                // Highlight follows the finger immediately, but nothing is committed yet.
                selectByTouch(x, y)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (centerMenuOpen) {
                    val idx = event.findPointerIndex(touchPointerId)
                    if (idx >= 0) {
                        val ux = event.getX(idx)
                        val uy = event.getY(idx)
                        val next = centerMenuPetalAt(ux, uy)
                        // Sliding towards a petal (or out of the centre circle) cancels long-press-to-hide.
                        if (next >= 0 || hypot(ux - cx, uy - cy) > centerR) {
                            removeCallbacks(centerLongPressRunnable)
                            centerLongPressStart = 0L
                        }
                        if (next != centerMenuTarget) {
                            centerMenuTarget = next
                            if (next >= 0) tickHaptic()
                            postInvalidateOnAnimation()
                        }
                    }
                    return true
                }
                if (!touchActive) return false
                val idx = event.findPointerIndex(touchPointerId)
                if (idx < 0) return true
                // Rotary dial: sliding around the ring moves the highlight slot by slot.
                selectByTouch(event.getX(idx), event.getY(idx))
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (centerLongPressFired) {
                    centerLongPressFired = false
                    return true
                }
                if (centerMenuOpen) {
                    removeCallbacks(centerLongPressRunnable)
                    centerLongPressStart = 0L
                    val idx = event.findPointerIndex(touchPointerId)
                    val target = if (idx >= 0) centerMenuPetalAt(event.getX(idx), event.getY(idx)) else -1
                    centerMenuOpen = false
                    centerMenuTarget = -1
                    touchPointerId = -1
                    // Action fires only when released on a petal (disabled petals do nothing).
                    if (target >= 0) runCenterMenuAction(target)
                    postInvalidateOnAnimation()
                    return true
                }
                if (!touchActive) return false
                val idx = event.findPointerIndex(touchPointerId)
                val wasInner = touchInner
                touchActive = false
                touchPointerId = -1
                if (idx < 0) {
                    return true
                }
                val ux = event.getX(idx)
                val uy = event.getY(idx)
                // Confirm on finger-up (抬手选择) only when released on a visible
                // bubble: hit that bubble's slot directly. Otherwise fall back to
                // angle mapping (covers a flick that lands far from the window)
                // and still require the finger to be on the newly selected bubble.
                // Lifting anywhere off a bubble (rim, gap, outside) selects nothing.
                val hitSlot = bubbleAt(ux, uy, wasInner)
                if (hitSlot >= 0) {
                    if (wasInner) {
                        if (hitSlot != controller.innerIndex) {
                            controller.selectInner(hitSlot)
                            onNavigated(inner = true)
                        }
                    } else if (hitSlot != controller.outerIndex) {
                        controller.selectOuter(hitSlot)
                        onNavigated(inner = false)
                    }
                } else {
                    selectByTouch(ux, uy)
                }
                if (hitSlot >= 0 || isTouchOnSelectedBubble(ux, uy)) {
                    if (wasInner) confirmInner() else confirmOuter()
                } else {
                    postInvalidateOnAnimation()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(centerLongPressRunnable)
                centerLongPressStart = 0L
                centerLongPressFired = false
                centerMenuOpen = false
                centerMenuTarget = -1
                touchActive = false
                touchPointerId = -1
                postInvalidateOnAnimation()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /**
     * Slot index of the visible bubble whose drawn circle contains (x, y), or
     * -1 when the point is not on any bubble. Mirrors the drawing geometry:
     * letter dial uses the fanned window (big trio at 0/±21°, medium ±41°);
     * other pages and the candidate ring use evenly spaced tapering bubbles.
     */
    private fun bubbleAt(x: Float, y: Float, inner: Boolean): Int {
        var best = -1
        var bestDist2 = Float.MAX_VALUE
        fun test(slot: Int, bx: Float, by: Float, radius: Float) {
            if (!RingMath.isOnBubble(x, y, bx, by, radius)) return
            val d2 = (x - bx) * (x - bx) + (y - by) * (y - by)
            if (d2 < bestDist2) {
                bestDist2 = d2
                best = slot
            }
        }
        if (inner) {
            val n = controller.candidates.size
            if (n == 0) return -1
            val sel = controller.innerIndex
            val step = 360.0 / n
            val base = innerBaseBubbleRadius()
            for (i in 0 until n) {
                val a = Math.toRadians(-90.0 + i * step)
                val scale = sizeFactor(slotDistance(i, sel, n), INNER_MAX_SCALE, INNER_MIN_FRAC, INNER_TAU)
                test(i, cx + innerR * cos(a).toFloat(), cy + innerR * sin(a).toFloat(), base * scale)
            }
            return best
        }
        val n = controller.items.size
        if (n == 0) return -1
        val sel = controller.outerIndex
        if (controller.page == Page.LETTERS && n >= 6) {
            val step = 360.0 / n
            val baseAngle = -90.0 + sel * step
            val bigR = letterBigBubbleRadius()
            val smallR = bigR * WINDOW_NEIGHBOR2_FRAC
            for (u in intArrayOf(0, 1, n - 1, 2, n - 2)) {
                val slot = RingMath.floorModIndex(sel + u, n)
                val a = Math.toRadians(baseAngle + RingMath.windowOffsetDeg(u, n))
                val r = if (u == 2 || u == n - 2) smallR else bigR
                test(slot, cx + outerR * cos(a).toFloat(), cy + outerR * sin(a).toFloat(), r)
            }
            return best
        }
        val step = 360.0 / n
        val base = outerBaseBubbleRadius(n)
        for (i in 0 until n) {
            val a = Math.toRadians(-90.0 + i * step)
            val scale = sizeFactor(slotDistance(i, sel, n), OUTER_LIST_MAX_SCALE, OUTER_MIN_FRAC, OUTER_TAU)
            test(i, cx + outerR * cos(a).toFloat(), cy + outerR * sin(a).toFloat(), base * scale)
        }
        return best
    }

    /**
     * True when (x, y) lies on the bubble currently highlighted, using the same
     * centre and radius as drawing. Lifting off it (far from the track, outside
     * the rim, between rings, ...) must not confirm anything.
     */
    private fun isTouchOnSelectedBubble(x: Float, y: Float): Boolean {
        if (touchInner) {
            val n = controller.candidates.size
            if (n == 0) return false
            val a = Math.toRadians(-90.0 + controller.innerIndex * 360.0 / n)
            val bx = cx + innerR * cos(a).toFloat()
            val by = cy + innerR * sin(a).toFloat()
            val radius = innerBaseBubbleRadius() * INNER_MAX_SCALE
            return RingMath.isOnBubble(x, y, bx, by, radius)
        }
        val n = controller.items.size
        if (n == 0) return false
        if (controller.page == Page.LETTERS && n >= 6) {
            val a = Math.toRadians(-90.0 + controller.outerIndex * 360.0 / n)
            val bx = cx + outerR * cos(a).toFloat()
            val by = cy + outerR * sin(a).toFloat()
            return RingMath.isOnBubble(x, y, bx, by, letterBigBubbleRadius())
        }
        val a = Math.toRadians(-90.0 + controller.outerIndex * 360.0 / n)
        val bx = cx + outerR * cos(a).toFloat()
        val by = cy + outerR * sin(a).toFloat()
        val radius = outerBaseBubbleRadius(n) * OUTER_LIST_MAX_SCALE
        return RingMath.isOnBubble(x, y, bx, by, radius)
    }

    // ---------------------------------------------------------------- centre tap menu
    // Petal indices: 0 = up (previous page), 1 = down (next page),
    // 2 = left (backspace), 3 = right (space, only when no composing letters).

    private fun centerMenuPetalRadius(): Float = dp(18f)

    private fun centerMenuPetalCenter(index: Int): Pair<Float, Float> {
        val d = centerR + centerMenuPetalRadius() * 0.62f
        return when (index) {
            0 -> Pair(cx, cy - d)
            1 -> Pair(cx, cy + d)
            2 -> Pair(cx - d, cy)
            else -> Pair(cx + d, cy)
        }
    }

    private fun centerMenuPetalAt(x: Float, y: Float): Int {
        val radius = centerMenuPetalRadius()
        for (i in 0 until 4) {
            val (px, py) = centerMenuPetalCenter(i)
            if (RingMath.isOnBubble(x, y, px, py, radius)) return i
        }
        return -1
    }

    private fun isCenterMenuEnabled(index: Int): Boolean = when (index) {
        0, 1 -> controller.innerVisible && controller.innerPageCount > 1
        2 -> true
        else -> controller.composing.isEmpty()
    }

    private fun runCenterMenuAction(index: Int) {
        if (!isCenterMenuEnabled(index)) return
        when (index) {
            0 -> if (controller.pageInner(-1)) onNavigated(inner = true)
            1 -> if (controller.pageInner(1)) onNavigated(inner = true)
            2 -> {
                // Deletes the last pinyin letter if composing, otherwise deletes text.
                val commands = controller.backspace()
                onConfirmed()
                dispatch(commands)
                invalidate()
            }
            3 -> {
                // Space is only allowed while the centre circle has no letters.
                if (controller.composing.isEmpty()) {
                    onConfirmed()
                    dispatch(listOf(Command.Commit(" ")))
                    invalidate()
                }
            }
        }
    }

    /**
     * Circular countdown drawn just outside the centre circle while the finger
     * rests on it. It starts as a full circle at touch-down and drains away
     * counterclockwise (the leading end retreats back to 12 o'clock) over the
     * long-press duration; when empty the keyboard hides itself.
     */
    private fun drawCenterLongPressProgress(canvas: Canvas, now: Long) {
        if (centerLongPressStart <= 0L || !centerMenuOpen) return
        val progress = ((now - centerLongPressStart).toFloat() / centerLongPressDurationMs).coerceIn(0f, 1f)
        val radius = centerR + dp(5f)
        val rect = RectF(cx - radius, cy - radius, cx + radius, cy + radius)

        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = dp(3.4f)
        paint.color = 0x3DFFFFFF
        canvas.drawCircle(cx, cy, radius, paint)
        val remaining = 1f - progress
        if (remaining > 0.001f) {
            paint.strokeWidth = dp(4.2f)
            paint.color = COLOR_ACCENT
            canvas.drawArc(rect, -90f, 360f * remaining, false, paint)
        }
        paint.strokeCap = Paint.Cap.BUTT
    }

    private fun drawCenterMenu(canvas: Canvas) {
        if (!centerMenuOpen) return
        val arrows = arrayOf("↑", "↓", "←", "→")
        val labels = arrayOf("上一页", "下一页", "删除", "空格")
        val baseR = centerMenuPetalRadius()
        for (i in 0 until 4) {
            val (px, py) = centerMenuPetalCenter(i)
            val enabled = isCenterMenuEnabled(i)
            val target = centerMenuTarget == i
            val r = baseR * if (target) 1.12f else 1f

            if (target) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(3f)
                paint.color = withAlpha(COLOR_ACCENT, 0x66)
                canvas.drawCircle(px, py, r + dp(4f), paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = when {
                !enabled -> 0x66161C2A
                target -> if (i == 2) COLOR_WARN else COLOR_ACCENT
                else -> COLOR_PANEL
            }
            canvas.drawCircle(px, py, r, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1f)
            paint.color = when {
                target -> 0x00000000
                enabled -> 0x55FFC857
                else -> 0x26FFFFFF
            }
            canvas.drawCircle(px, py, r, paint)

            val arrowColor = when {
                !enabled -> withAlpha(COLOR_MUTED, 0x66)
                target -> COLOR_DARK
                else -> if (i == 2) COLOR_WARN else COLOR_ACCENT
            }
            val labelColor = when {
                !enabled -> withAlpha(COLOR_MUTED, 0x66)
                target -> COLOR_DARK
                else -> COLOR_TEXT
            }
            drawTextCentered(canvas, arrows[i], px, py - r * 0.26f, r * 0.50f, arrowColor, bold = true)
            drawTextCentered(
                canvas, labels[i], px, py + r * 0.32f, r * 0.36f, labelColor,
                bold = target, maxWidth = r * 1.58f,
            )
        }
    }

    /** Maps a touch point to a slot by its angle and moves the highlight there. */
    private fun selectByTouch(x: Float, y: Float) {
        val angle = Math.toDegrees(atan2((y - cy).toDouble(), (x - cx).toDouble())).toFloat()
        if (touchInner) {
            val n = controller.candidates.size
            if (n == 0) return
            val next = RingMath.slotForAngle(angle, n, controller.innerIndex, TOUCH_MARGIN)
            if (next != controller.innerIndex) {
                controller.selectInner(next)
                onNavigated(inner = true)
            }
        } else {
            val n = controller.items.size
            if (n == 0) return
            val next = if (controller.page == Page.LETTERS && n >= 6) {
                RingMath.slotForVisualAngle(angle, n, controller.outerIndex, TOUCH_MARGIN)
            } else {
                RingMath.slotForAngle(angle, n, controller.outerIndex, TOUCH_MARGIN)
            }
            if (next != controller.outerIndex) {
                controller.selectOuter(next)
                onNavigated(inner = false)
            }
        }
    }

    // ------------------------------------------------------------------ actions

    private fun confirmOuter() {
        val commands = controller.pressOuter()
        onSettingsChanged?.invoke()
        onConfirmed()
        dispatch(commands)
        invalidate()
    }

    private fun confirmInner() {
        val commands = controller.pressInner()
        if (commands.isEmpty()) return
        onConfirmed()
        dispatch(commands)
        invalidate()
    }

    private fun dispatch(commands: List<Command>): Boolean {
        if (commands.isEmpty()) return false
        onCommand?.invoke(commands)
        return true
    }

    private fun onNavigated(inner: Boolean) {
        bounceInner = inner
        bounceIndex = if (inner) controller.innerIndex else controller.outerIndex
        bounceStart = SystemClock.uptimeMillis()
        tickHaptic()
        postInvalidateOnAnimation()
    }

    private fun onConfirmed() {
        bounceInner = false
        bounceIndex = controller.outerIndex
        bounceStart = SystemClock.uptimeMillis()
        tickHaptic()
        postInvalidateOnAnimation()
    }

    private fun tickHaptic() {
        if (controller.vibrateEnabled) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    // ------------------------------------------------------------------ geometry

    private fun updateGeometry() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        // Size the ring from the physical screen, not from this view's window,
        // because in overlay mode the window is only a square around the ring.
        val metrics = resources.displayMetrics
        val unit = min(metrics.widthPixels, metrics.heightPixels).toFloat()
        outerR = outerRingRadiusPx(unit, density)
        innerR = outerR * INNER_RATIO
        centerR = innerR - innerBaseBubbleRadius() * INNER_MAX_SCALE - dp(2.5f)

        getLocationOnScreen(loc)
        var px: Float
        var py: Float
        if (cursorScreenX.isNaN() || cursorScreenY.isNaN()) {
            px = w / 2f
            py = h / 2f
        } else {
            px = cursorScreenX - loc[0]
            py = cursorScreenY - loc[1]
        }
        val maxR = outerR + dp(RING_EXTENT_DP)
        val pad = dp(4f)
        val minX = maxR + pad
        val maxX = w - maxR - pad
        val minY = maxR + pad
        val maxY = h - maxR - pad
        cx = if (maxX >= minX) px.coerceIn(minX, maxX) else w / 2f
        cy = if (maxY >= minY) py.coerceIn(minY, maxY) else h / 2f
    }

    /** Largest (selected) bubble radius on the outer ring; all others taper down from it. */
    private fun outerBaseBubbleRadius(n: Int): Float {
        if (n <= 0) return dp(10f)
        val spacing = (2.0 * Math.PI * outerR / n).toFloat()
        return min(spacing * 0.46f, dp(OUTER_BASE_MAX_DP))
    }

    private fun innerBaseBubbleRadius(): Float {
        val spacing = (2.0 * Math.PI * innerR / ChineseEngine.DEFAULT_LIMIT).toFloat()
        return min(spacing * 0.46f, dp(INNER_BASE_MAX_DP))
    }

    /** Circular slot distance between [a] and [b] on a ring with [n] slots. */
    private fun slotDistance(a: Int, b: Int, n: Int): Int {
        if (n <= 0) return 0
        val d = abs(a - b) % n
        return min(d, n - d)
    }

    /**
     * Bubble size factor for a slot [dist] steps away from the selected slot.
     * The selected bubble and its immediate left/right neighbours (dist <= 1)
     * share the full size ([maxScale]) — three equal big bubbles like a
     * rotary dial's finger window — and every slot further away shrinks
     * geometrically, never below [minFrac] * maxScale.
     */
    private fun sizeFactor(dist: Int, maxScale: Float, minFrac: Float, tau: Float): Float {
        if (dist <= 1) return maxScale
        val f = minFrac + (1f - minFrac) * kotlin.math.exp(-(dist - 1) / tau).toFloat()
        return maxScale * f
    }

    private fun currentSize(
        index: Int,
        n: Int,
        selected: Int,
        from: Int,
        to: Int,
        t: Float,
        maxScale: Float,
        minFrac: Float,
        tau: Float,
    ): Float {
        val fFrom = sizeFactor(slotDistance(index, from, n), maxScale, minFrac, tau)
        val fTo = sizeFactor(slotDistance(index, to, n), maxScale, minFrac, tau)
        return fFrom + (fTo - fFrom) * t
    }

    /** Eased 0..1 progress of a selection-morph animation starting at [start]. */
    private fun animProgress(now: Long, start: Long): Float {
        if (start <= 0L) return 1f
        val p = ((now - start).toFloat() / morphDuration).coerceIn(0f, 1f)
        val inv = 1f - p
        return 1f - inv * inv * inv
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        updateGeometry()

        val now = SystemClock.uptimeMillis()
        val elapsed = now - bounceStart
        val bounce = if (bounceStart > 0L && elapsed in 0 until bounceDuration) {
            1f - elapsed.toFloat() / bounceDuration
        } else {
            0f
        }

        var animating = drawOuterRing(canvas, bounce, now)
        animating = drawInnerRing(canvas, bounce, now) || animating
        drawCenter(canvas)
        drawCenterMenu(canvas)
        drawCenterLongPressProgress(canvas, now)

        if (bounce > 0f || animating || centerLongPressStart > 0L) postInvalidateOnAnimation()
    }

    /** Draws the outer ring; returns true while the selection morph is still running. */
    private fun drawOuterRing(canvas: Canvas, bounce: Float, now: Long): Boolean {
        val items = controller.items
        val n = items.size
        if (n == 0) return false

        val sel = controller.outerIndex
        if (controller.page == Page.LETTERS && n >= 6) {
            return drawLetterDial(canvas, bounce, items, n, sel, now)
        }
        // Leaving the letters page clears the goo dial state so it re-seeds on return.
        letterDialReady = false
        letterTargetSel = -1
        letterVel = 0f
        letterMotion = 0f

        if (sel != outerMorphTo) {
            outerMorphFrom = if (outerMorphTo < 0) sel else outerMorphTo
            outerMorphTo = sel
            outerMorphStart = now
        }
        val t = animProgress(now, outerMorphStart)
        val animating = t < 1f

        val step = 360.0 / n
        val base = outerBaseBubbleRadius(n)
        val shiftActive = controller.page == Page.LETTERS && controller.shift

        // Draw far bubbles first and the selected bubble last, so overlapping
        // neighbours always sit behind the bigger bubbles closer to the selection.
        val order = (0 until n).sortedByDescending { slotDistance(it, sel, n) }
        for (i in order) {
            if (i == sel) continue
            val a = Math.toRadians(-90.0 + i * step)
            val cosA = cos(a).toFloat()
            val sinA = sin(a).toFloat()
            val x = cx + outerR * cosA
            val y = cy + outerR * sinA
            val item = items[i]
            val b = if (!bounceInner && bounceIndex == i) bounce else 0f
            val scale = currentSize(
                i, n, sel, outerMorphFrom, outerMorphTo, t,
                OUTER_LIST_MAX_SCALE, OUTER_MIN_FRAC, OUTER_TAU,
            )
            val radius = base * scale
            val dim = (0.52f + 0.48f * (scale / OUTER_LIST_MAX_SCALE)).coerceIn(0.52f, 1f)

            var fill = if (item.functionKey) COLOR_FUNC else COLOR_PANEL
            var textColor = if (item.functionKey) COLOR_FUNC_TEXT else COLOR_TEXT
            if (item.action == RingAction.SHIFT && shiftActive) {
                fill = COLOR_SHIFT_ON
                textColor = COLOR_ACCENT
            }
            drawBubble(
                canvas = canvas, x = x, y = y, radius = radius, label = item.label,
                selected = false, bounce = b,
                fill = fill, selectedFill = COLOR_ACCENT,
                textColor = textColor, selectedTextColor = COLOR_DARK,
                alpha = dim,
            )
        }
        // Selected bubble on top of everything.
        run {
            val i = sel
            val a = Math.toRadians(-90.0 + i * step)
            val x = cx + outerR * cos(a).toFloat()
            val y = cy + outerR * sin(a).toFloat()
            val item = items[i]
            val b = if (!bounceInner && bounceIndex == i) bounce else 0f
            drawBubble(
                canvas = canvas, x = x, y = y, radius = base * OUTER_LIST_MAX_SCALE, label = item.label,
                selected = true, bounce = b,
                fill = if (item.functionKey) COLOR_FUNC else COLOR_PANEL,
                selectedFill = if (item.functionKey) COLOR_ACCENT_FUNC else COLOR_ACCENT,
                textColor = if (item.functionKey) COLOR_FUNC_TEXT else COLOR_TEXT,
                selectedTextColor = COLOR_DARK,
                alpha = 1f,
            )
        }
        return animating
    }

    /**
     * Letter dial drawn as viscous goo droplets. The digitized window layout is
     * interpolated from a continuous selection position driven by an under-damped
     * spring, so switching selection makes the window glide, overshoot and settle.
     * While moving, adjacent bubbles stretch along the orbit, highlight colour
     * blends old→new, and near-touching droplets pull a concave liquid neck between
     * them (World-of-Goo style) that thins as the gaps open.
     */
    private fun drawLetterDial(
        canvas: Canvas, bounce: Float, items: List<RingItem>, n: Int, sel: Int, now: Long,
    ): Boolean {
        val step = 360.0 / n
        val bigR = letterBigBubbleRadius()
        val smallR = bigR * WINDOW_NEIGHBOR2_FRAC
        val dotR = dp(2.4f)

        if (!letterDialReady) {
            letterDialReady = true
            letterTargetSel = sel
            letterTargetPos = sel.toFloat()
            letterDisplayPos = sel.toFloat()
            letterVel = 0f
            letterAnimTime = now
        } else if (sel != letterTargetSel) {
            val cur = RingMath.floorModIndex(letterTargetSel, n)
            var delta = (sel - cur).toFloat()
            if (delta > n / 2f) delta -= n
            if (delta < -n / 2f) delta += n
            letterTargetPos += delta
            letterTargetSel = sel
            // Big absolute jumps (e.g. joystick pointing across the dial) snap so the
            // visual stays responsive; neighbouring steps always animate as goo.
            if (abs(delta) > 4.5f) {
                letterDisplayPos = letterTargetPos
                letterVel = 0f
                letterAnimTime = now
            }
        }

        val last = letterAnimTime
        letterAnimTime = now
        val dt = if (last > 0L) ((now - last).coerceIn(0L, 50L)).toFloat() / 1000f else 1f / 60f
        var remaining = dt
        while (remaining > 0f) {
            val h = min(remaining, 1f / 120f)
            val disp = (letterTargetPos - letterDisplayPos).coerceIn(-2.5f, 2.5f)
            val accel = 64f * disp - 8.32f * letterVel
            letterVel = (letterVel + accel * h).coerceIn(-16f, 16f)
            letterDisplayPos += letterVel * h
            remaining -= h
        }
        if (abs(letterTargetPos - letterDisplayPos) < 0.0005f && abs(letterVel) < 0.002f) {
            letterDisplayPos = letterTargetPos
            letterVel = 0f
        }
        val animating = abs(letterTargetPos - letterDisplayPos) > 0.001f || abs(letterVel) > 0.02f
        val motion = (abs(letterVel) * 0.55f).coerceIn(0f, 1f)
        letterMotion = motion
        val stretch = (letterVel * 0.022f).coerceIn(-0.16f, 0.16f)

        val baseInt = kotlin.math.floor(letterDisplayPos).toInt()
        val frac = (letterDisplayPos - baseInt).coerceIn(0f, 1f)
        val selA = RingMath.floorModIndex(baseInt, n)
        val selB = RingMath.floorModIndex(baseInt + 1, n)

        paint.style = Paint.Style.FILL
        paint.color = 0x66FFFFFF
        var count = 0
        val stA = FloatArray(3)
        val stB = FloatArray(3)
        for (i in 0 until n) {
            letterSlotState(selA, i, n, step, bigR, smallR, dotR, stA)
            letterSlotState(selB, i, n, step, bigR, smallR, dotR, stB)
            var dAng = stB[0] - stA[0]
            while (dAng > 180f) dAng -= 360f
            while (dAng < -180f) dAng += 360f
            val angle = stA[0] + dAng * frac
            val radius = stA[1] + (stB[1] - stA[1]) * frac
            val opacity = stA[2] + (stB[2] - stA[2]) * frac
            val rad = Math.toRadians(angle.toDouble())
            val x = cx + outerR * cos(rad).toFloat()
            val y = cy + outerR * sin(rad).toFloat()

            if (radius <= dotR * 1.02f) {
                canvas.drawCircle(x, y, dotR, paint)
                continue
            }
            if (opacity <= 0.02f || count >= gooBubbles.size) continue
            val b = gooBubbles[count++]
            val item = items[i]
            val accentWeight = when {
                i == selA -> 1f - frac
                i == selB -> frac
                else -> 0f
            }.coerceIn(0f, 1f)
            val accentFill = if (item.functionKey) COLOR_ACCENT_FUNC else COLOR_ACCENT
            var baseFill = if (item.functionKey) COLOR_FUNC else COLOR_PANEL
            var baseText = if (item.functionKey) COLOR_FUNC_TEXT else COLOR_TEXT
            if (item.action == RingAction.SHIFT && controller.shift) {
                baseFill = COLOR_SHIFT_ON
                baseText = COLOR_ACCENT
            }
            b.itemIndex = i
            b.x = x
            b.y = y
            b.radius = radius
            b.opacity = opacity.coerceIn(0f, 1f)
            b.accent = accentWeight
            b.accentFill = accentFill
            b.fill = blendColor(baseFill, accentFill, accentWeight)
            val textWeight = Math.pow(accentWeight.toDouble(), 0.62).toFloat()
            b.textColor = blendColor(baseText, COLOR_DARK, textWeight)
            b.bounce = if (!bounceInner && bounceIndex == i) bounce else 0f
            val grow = ((radius - dotR) / (smallR - dotR).coerceAtLeast(1f)).coerceIn(0f, 1f)
            val labelFade = when {
                grow <= 0.55f -> 0f
                grow >= 0.95f -> 1f
                else -> {
                    val q = (grow - 0.55f) / 0.40f
                    q * q * (3f - 2f * q)
                }
            }
            b.labelAlpha = (b.opacity * labelFade).coerceIn(0f, 1f)
        }

        val angleOf = FloatArray(count)
        for (k in 0 until count) {
            val b = gooBubbles[k]
            angleOf[k] = Math.toDegrees(atan2((b.y - cy).toDouble(), (b.x - cx).toDouble())).toFloat()
        }

        // Draw non-highlighted droplet bodies first, accent droplet last.
        for (pass in 0..1) {
            for (k in 0 until count) {
                val b = gooBubbles[k]
                if ((pass == 1) != (b.accent > 0.5f)) continue
                drawGooBubbleBody(
                    canvas, b.x, b.y, b.radius, b.fill, b.accentFill, b.opacity,
                    b.accent, stretch, angleOf[k] + 90f, b.bounce,
                )
            }
        }

        // Liquid necks sit on top of the droplet bodies (covering their facing rims)
        // and behind the labels: neighbouring droplets fuse with a concave waist that
        // stretches and snaps as the spring moves them apart.
        if (motion > 0.02f && count >= 2) {
            val maxGap = bigR * 0.55f
            for (i in 0 until count) {
                for (j in i + 1 until count) {
                    val b1 = gooBubbles[i]
                    val b2 = gooBubbles[j]
                    if (b1.opacity < 0.15f || b2.opacity < 0.15f) continue
                    val d = hypot(b2.x - b1.x, b2.y - b1.y)
                    if (d > b1.radius + b2.radius + maxGap) continue
                    if (d < abs(b1.radius - b2.radius) + 1f) continue
                    drawGooBridge(canvas, b1, b2, motion, maxGap)
                }
            }
        }

        // The highlight itself is sticky goo: while transferring between two slots it
// visibly pulls a glossy viscous strand between a shrinking blob and a growing one.
        drawAccentGooTransfer(canvas, count)

        // Labels stay upright and un-deformed above the goo.
        for (pass in 0..1) {
            for (k in 0 until count) {
                val b = gooBubbles[k]
                if ((pass == 1) != (b.accent > 0.5f)) continue
                drawGooBubbleLabel(
                    canvas, b.x, b.y, b.radius * (1f + 0.08f * b.bounce),
                    items[b.itemIndex].label, b.textColor, b.labelAlpha, b.accent > 0.5f,
                )
            }
        }
        return animating
    }

    /** Fills [out] with [angleDeg, radius, labelAlpha] for slot [i] in an integer-selection layout. */
    private fun letterSlotState(
        sel: Int, i: Int, n: Int, step: Double, bigR: Float, smallR: Float, dotR: Float, out: FloatArray,
    ) {
        val u = RingMath.floorModIndex(i - sel, n)
        val base = (-90.0 + sel * step).toFloat()
        val off: Float
        val r: Float
        val alpha: Float
        when (u) {
            0 -> { off = 0f; r = bigR; alpha = 1f }
            1 -> { off = RingMath.WINDOW_SPREAD_1.toFloat(); r = bigR; alpha = 1f }
            n - 1 -> { off = -RingMath.WINDOW_SPREAD_1.toFloat(); r = bigR; alpha = 1f }
            2 -> { off = RingMath.WINDOW_SPREAD_2.toFloat(); r = smallR; alpha = 0.88f }
            n - 2 -> { off = -RingMath.WINDOW_SPREAD_2.toFloat(); r = smallR; alpha = 0.88f }
            else -> {
                var o = RingMath.windowOffsetDeg(u, n).toFloat()
                if (o > 180f) o -= 360f
                off = o
                r = dotR
                alpha = 0f
            }
        }
        out[0] = base + off
        out[1] = r
        out[2] = alpha
    }

    /** Draws a droplet body as a slightly deformable oval (no label). */
    private fun drawGooBubbleBody(
        canvas: Canvas, x: Float, y: Float, radius: Float,
        fill: Int, accentFill: Int, opacity: Float,
        accent: Float, stretch: Float, tangentDeg: Float, bounce: Float,
    ) {
        val r = radius * (1f + 0.08f * bounce)
        val a = opacity.coerceIn(0f, 1f)
        if (a <= 0.01f) return

        canvas.save()
        canvas.rotate(tangentDeg, x, y)
        canvas.scale(1f + stretch, 1f - stretch * 0.45f, x, y)
        val glow = if (accent > 0.72f) (accent - 0.72f) / 0.28f else 0f
        if (glow > 0.02f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(3f)
            paint.color = withAlpha(accentFill, (0x66 * glow * a).toInt().coerceIn(0, 255))
            canvas.drawCircle(x, y, r + dp(4f), paint)
        }
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(fill, (Color.alpha(fill) * a).toInt().coerceIn(0, 255))
        canvas.drawCircle(x, y, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        paint.color = withAlpha(0xFFFFFF, (0x38 * a).toInt().coerceIn(0, 255))
        canvas.drawCircle(x, y, r, paint)
        canvas.restore()
    }

    /** Upright label drawn above the goo layer. */
    private fun drawGooBubbleLabel(
        canvas: Canvas, x: Float, y: Float, r: Float, label: String,
        textColor: Int, labelAlpha: Float, bold: Boolean,
    ) {
        if (labelAlpha <= 0.01f) return
        textPaint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        textPaint.textSize = 100f
        val measured = textPaint.measureText(label).coerceAtLeast(1f)
        val byWidth = r * 1.62f * 100f / measured
        val textSize = min(r * 1.05f, byWidth)
        drawTextCentered(
            canvas, label, x, y, textSize,
            withAlpha(textColor, (Color.alpha(textColor) * labelAlpha).toInt().coerceIn(0, 255)),
            bold,
        )
    }

    /** Concave liquid meniscus between two nearby bubbles, gradient-blended by their fills. */
    private fun drawGooBridge(canvas: Canvas, b1: GooBubble, b2: GooBubble, strength: Float, maxGap: Float) {
        val dx = b2.x - b1.x
        val dy = b2.y - b1.y
        val d = hypot(dx, dy)
        if (d <= 0.5f) return
        val r1 = b1.radius
        val r2 = b2.radius
        val gap = d - r1 - r2
        val theta = atan2(dy.toDouble(), dx.toDouble())
        val gapC = (gap / maxGap).coerceIn(0f, 1f)
        val beta = Math.toRadians(62.0 - 20.0 * gapC)
        val pull = min(r1, r2) * (0.55f - 0.42f * gapC)
        val x1t = b1.x + r1 * cos(theta - beta).toFloat()
        val y1t = b1.y + r1 * sin(theta - beta).toFloat()
        val x1b = b1.x + r1 * cos(theta + beta).toFloat()
        val y1b = b1.y + r1 * sin(theta + beta).toFloat()
        val x2t = b2.x + r2 * cos(theta + Math.PI + beta).toFloat()
        val y2t = b2.y + r2 * sin(theta + Math.PI + beta).toFloat()
        val x2b = b2.x + r2 * cos(theta + Math.PI - beta).toFloat()
        val y2b = b2.y + r2 * sin(theta + Math.PI - beta).toFloat()
        val mx = (b1.x + b2.x) * 0.5f
        val my = (b1.y + b2.y) * 0.5f
        val nx = -sin(theta).toFloat()
        val ny = cos(theta).toFloat()
        gooPath.reset()
        gooPath.moveTo(x1t, y1t)
        gooPath.quadTo(mx - nx * pull, my - ny * pull, x2t, y2t)
        gooPath.lineTo(x2b, y2b)
        gooPath.quadTo(mx + nx * pull, my + ny * pull, x1b, y1b)
        gooPath.close()

        val visibility = (strength * 4f).coerceIn(0f, 1f)
        val a1 = (Color.alpha(b1.fill) * b1.opacity * visibility).toInt().coerceIn(0, 255)
        val a2 = (Color.alpha(b2.fill) * b2.opacity * visibility).toInt().coerceIn(0, 255)
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            b1.x, b1.y, b2.x, b2.y,
            intArrayOf(withAlpha(b1.fill, a1), withAlpha(b2.fill, a2)),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawPath(gooPath, paint)
        paint.shader = null
    }

    /**
     * Draws the glossy "taffy pull" of the selection highlight itself. Given the
     * two bubbles sharing highlight weight (the active one and the one it is
     * being pulled towards), it renders a shrinking blob, a growing blob, and a
     * curved, pinched strand between them that thins to a thread before snapping.
     */
    private fun drawAccentGooTransfer(canvas: Canvas, count: Int) {
        var ia = -1
        var ib = -1
        var wa = 0f
        var wb = 0f
        for (k in 0 until count) {
            val w = gooBubbles[k].accent
            if (w <= 0.025f) continue
            if (w > wa) {
                ib = ia; wb = wa
                ia = k; wa = w
            } else if (w > wb) {
                ib = k; wb = w
            }
        }
        if (ia < 0 || ib < 0 || wb <= 0.025f) return
        val bA = gooBubbles[ia]
        val bB = gooBubbles[ib]
        val rA = bA.radius * (1f + 0.08f * bA.bounce) * Math.pow(wa.toDouble(), 0.70).toFloat()
        val rB = bB.radius * (1f + 0.08f * bB.bounce) * Math.pow(wb.toDouble(), 0.70).toFloat()
        val baseR = min(bA.radius, bB.radius)

        // Curved centre line bulging slightly outward along the ring arc.
        val dx = bB.x - bA.x
        val dy = bB.y - bA.y
        val midX = (bA.x + bB.x) * 0.5f
        val midY = (bA.y + bB.y) * 0.5f
        var rx = midX - cx
        var ry = midY - cy
        val rl = hypot(rx, ry)
        if (rl > 0.001f) { rx /= rl; ry /= rl }
        val ctrlX = midX + rx * baseR * 0.44f
        val ctrlY = midY + ry * baseR * 0.44f

        // Neck half-width swells in the middle of the transfer, then stretches
        // thin as one blob drains into the other.
        val shared = (4f * wa * wb).coerceIn(0f, 1f)
        val neckHalf = baseR * 0.34f * Math.pow(shared.toDouble(), 0.72).toFloat()

        val samples = 14
        val path = gooPath
        path.reset()
        // Upper edge then lower edge reversed -> closed ribbon.
        val ux = FloatArray(samples + 1)
        val uy = FloatArray(samples + 1)
        val lx = FloatArray(samples + 1)
        val ly = FloatArray(samples + 1)
        for (s in 0..samples) {
            val t = s.toFloat() / samples
            val it = 1f - t
            val px = it * it * bA.x + 2f * it * t * ctrlX + t * t * bB.x
            val py = it * it * bA.y + 2f * it * t * ctrlY + t * t * bB.y
            // derivative of quadratic bezier
            val tx = 2f * it * (ctrlX - bA.x) + 2f * t * (bB.x - ctrlX)
            val ty = 2f * it * (ctrlY - bA.y) + 2f * t * (bB.y - ctrlY)
            val tl = hypot(tx, ty).coerceAtLeast(0.001f)
            val nx = -ty / tl
            val ny = tx / tl
            val pin = abs(2f * t - 1f)
            val half = neckHalf * (0.82f + 0.26f * pin * pin)
            ux[s] = px + nx * half
            uy[s] = py + ny * half
            lx[s] = px - nx * half
            ly[s] = py - ny * half
        }
        path.moveTo(ux[0], uy[0])
        for (s in 1..samples) path.lineTo(ux[s], uy[s])
        for (s in samples downTo 0) path.lineTo(lx[s], ly[s])
        path.close()

        // Slightly brighter accent than the tinted bubble body so the wet strand reads clearly.
        val colA = withAlpha(bA.accentFill, 248)
        val colB = withAlpha(bB.accentFill, 248)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.alpha = 255
        paint.shader = LinearGradient(
            bA.x, bA.y, bB.x, bB.y,
            intArrayOf(colA, colB), null, Shader.TileMode.CLAMP,
        )
        canvas.drawPath(path, paint)
        // Round drained / bulging blobs on top of the ribbon ends.
        if (rA > 0.5f) canvas.drawCircle(bA.x, bA.y, rA, paint)
        if (rB > 0.5f) canvas.drawCircle(bB.x, bB.y, rB, paint)
        paint.shader = null
    }

    private fun blendColor(c1: Int, c2: Int, t: Float): Int {
        val u = t.coerceIn(0f, 1f)
        val a = (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * u).toInt().coerceIn(0, 255)
        val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * u).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * u).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * u).toInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    /** Big-bubble radius on the letter dial: sized from the spread chord so the trio just touch. */
    private fun letterBigBubbleRadius(): Float {
        val chord = 2f * outerR * kotlin.math.sin(Math.toRadians(RingMath.WINDOW_SPREAD_1 / 2.0)).toFloat()
        return min(chord * 0.52f, dp(46f))
    }

    /** Draws the inner candidate ring; returns true while its selection morph is running. */
    private fun drawInnerRing(canvas: Canvas, bounce: Float, now: Long): Boolean {
        if (!controller.innerVisible) return false
        val cands = controller.candidates
        val n = cands.size
        if (n == 0) return false

        val sel = controller.innerIndex
        val pageChanged = controller.innerPage != innerMorphPage
        if (sel != innerMorphTo || pageChanged) {
            innerMorphFrom = if (innerMorphTo < 0 || pageChanged) sel else innerMorphTo
            innerMorphTo = sel
            innerMorphPage = controller.innerPage
            innerMorphStart = now
        }
        val t = animProgress(now, innerMorphStart)
        val animating = t < 1f

        val step = 360.0 / n
        val base = innerBaseBubbleRadius()

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.5f)
        paint.color = 0x404DD0E1
        canvas.drawCircle(cx, cy, innerR, paint)

        // Liquid selection hand-off: the cyan highlight stretches from old to new
        // candidate, elastically deforming nearby droplets while they resize.
        val rawP = if (innerMorphStart <= 0L) 1f else ((now - innerMorphStart).toFloat() / morphDuration).coerceIn(0f, 1f)
        val motion = (4f * rawP * (1f - rawP)).coerceIn(0f, 1f)
        var dir = (innerMorphTo - innerMorphFrom).toFloat()
        if (dir > n / 2f) dir -= n
        if (dir < -n / 2f) dir += n
        val stretch = (if (dir >= 0f) 1f else -1f) * 0.11f * motion

        var count = 0
        for (i in 0 until n) {
            val a = Math.toRadians(-90.0 + i * step)
            val x = cx + innerR * cos(a).toFloat()
            val y = cy + innerR * sin(a).toFloat()
            val bPulse = if (bounceInner && bounceIndex == i) bounce else 0f
            val scale = currentSize(
                i, n, sel, innerMorphFrom, innerMorphTo, t,
                INNER_MAX_SCALE, INNER_MIN_FRAC, INNER_TAU,
            )
            val radius = base * scale
            val dim = (0.58f + 0.42f * (scale / INNER_MAX_SCALE)).coerceIn(0.58f, 1f)
            val accentWeight = when {
                innerMorphFrom == innerMorphTo -> if (i == sel) 1f else 0f
                i == innerMorphFrom -> 1f - t
                i == innerMorphTo -> t
                else -> 0f
            }.coerceIn(0f, 1f)
            val b = gooBubbles[count++]
            b.itemIndex = i
            b.x = x
            b.y = y
            b.radius = radius
            b.opacity = max(dim, accentWeight)
            b.accent = accentWeight
            b.accentFill = COLOR_CYAN
            b.fill = blendColor(COLOR_CANDIDATE, COLOR_CYAN, accentWeight)
            val textWeight = Math.pow(accentWeight.toDouble(), 0.62).toFloat()
            b.textColor = blendColor(COLOR_TEXT, COLOR_DARK, textWeight)
            b.bounce = bPulse
            b.labelAlpha = max(0.62f, b.opacity)
        }

        for (pass in 0..1) {
            for (k in 0 until count) {
                val b = gooBubbles[k]
                if ((pass == 1) != (b.accent > 0.5f)) continue
                val angleDeg = -90f + b.itemIndex * step.toFloat()
                drawGooBubbleBody(
                    canvas, b.x, b.y, b.radius, b.fill, b.accentFill, b.opacity,
                    b.accent, stretch, angleDeg + 90f, b.bounce,
                )
            }
        }
        if (motion > 0.02f && count >= 2) {
            val maxGap = base * INNER_MAX_SCALE * 0.55f
            for (i in 0 until count) {
                for (j in i + 1 until count) {
                    val b1 = gooBubbles[i]
                    val b2 = gooBubbles[j]
                    val d = hypot(b2.x - b1.x, b2.y - b1.y)
                    if (d > b1.radius + b2.radius + maxGap) continue
                    if (d < abs(b1.radius - b2.radius) + 1f) continue
                    drawGooBridge(canvas, b1, b2, motion, maxGap)
                }
            }
        }
        // Sticky highlight transfer for the candidate ring as well.
        drawAccentGooTransfer(canvas, count)
        for (pass in 0..1) {
            for (k in 0 until count) {
                val b = gooBubbles[k]
                if ((pass == 1) != (b.accent > 0.5f)) continue
                drawGooBubbleLabel(
                    canvas, b.x, b.y, b.radius * (1f + 0.08f * b.bounce),
                    cands[b.itemIndex], b.textColor, b.labelAlpha, b.accent > 0.5f,
                )
            }
        }
        return animating
    }

    private fun drawBubble(
        canvas: Canvas,
        x: Float,
        y: Float,
        radius: Float,
        label: String,
        selected: Boolean,
        bounce: Float,
        fill: Int,
        selectedFill: Int,
        textColor: Int,
        selectedTextColor: Int,
        alpha: Float = 1f,
        labelWidthFactor: Float = 1.62f,
    ) {
        val r = radius * (1f + 0.10f * bounce)
        val fillColor = if (selected) selectedFill else withAlpha(fill, (Color.alpha(fill) * alpha).toInt())
        val labelColor = if (alpha >= 0.999f) {
            if (selected) selectedTextColor else textColor
        } else {
            val base = if (selected) selectedTextColor else textColor
            withAlpha(base, (Color.alpha(base) * max(0.62f, alpha)).toInt())
        }

        if (selected) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(3f)
            paint.color = withAlpha(selectedFill, 0x66)
            canvas.drawCircle(x, y, r + dp(4f), paint)
        }

        paint.style = Paint.Style.FILL
        paint.color = fillColor
        canvas.drawCircle(x, y, r, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        paint.color = if (selected) 0x00000000 else withAlpha(0xFFFFFF, (0x38 * alpha).toInt())
        canvas.drawCircle(x, y, r, paint)

        // Auto-fit label: measure at 100px then scale down to the bubble.
        val typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        textPaint.typeface = typeface
        textPaint.textSize = 100f
        val measured = textPaint.measureText(label).coerceAtLeast(1f)
        val byWidth = r * labelWidthFactor * 100f / measured
        // Keep a tiny bubble's glyph legible-ish while never overflowing it.
        val textSize = min(r * 1.05f, byWidth)
        drawTextCentered(canvas, label, x, y, textSize, labelColor, selected)
    }

    private fun drawCenter(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.color = COLOR_CENTER
        canvas.drawCircle(cx, cy, centerR, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.5f)
        paint.color = 0x40FFFFFF
        canvas.drawCircle(cx, cy, centerR, paint)

        val mainY = cy - centerR * 0.16f
        val hintY = cy + centerR * 0.44f
        val hintMaxW = centerR * 1.72f
        val hintSize = min(dp(8.5f), centerR * 0.19f)

        when (controller.page) {
            Page.LETTERS -> {
                if (controller.isComposing) {
                    val display = controller.composing
                    val pages = controller.innerPageCount
                    if (controller.candidates.isEmpty()) {
                        val size = min(dp(22f), centerR * 1.5f / max(1, display.length))
                        drawTextCentered(canvas, display, cx, mainY, size, COLOR_ACCENT, bold = true, maxWidth = hintMaxW)
                        drawTextCentered(canvas, "无候选 · B 删除", cx, hintY, hintSize, COLOR_WARN, bold = false, maxWidth = hintMaxW)
                    } else if (pages > 1) {
                        // Paged candidates: pinyin on top, page badge + flip hints below.
                        val size = min(dp(19f), centerR * 1.35f / max(1, display.length))
                        drawTextCentered(
                            canvas, display, cx, cy - centerR * 0.36f, size, COLOR_ACCENT, bold = true, maxWidth = hintMaxW,
                        )
                        val badge = "${controller.innerPage + 1}/${pages} 页"
                        drawTextCentered(
                            canvas, badge, cx, cy + centerR * 0.14f,
                            min(dp(10f), centerR * 0.21f), COLOR_CYAN, bold = true, maxWidth = hintMaxW,
                        )
                        drawTextCentered(
                            canvas, "L1/R1 翻页 · 点中圈更多", cx, cy + centerR * 0.50f,
                            hintSize, COLOR_MUTED, bold = false, maxWidth = centerR * 1.86f,
                        )
                    } else {
                        val size = min(dp(22f), centerR * 1.5f / max(1, display.length))
                        drawTextCentered(canvas, display, cx, mainY, size, COLOR_ACCENT, bold = true, maxWidth = hintMaxW)
                        drawTextCentered(canvas, "右摇杆选字 · 按下确认", cx, hintY, hintSize, COLOR_MUTED, bold = false, maxWidth = hintMaxW)
                    }
                } else {
                    // Inner ring: translucent "ghost bubble" previewing the current
                    // outer selection (rotary-dial style), opacity tunable in the menu.
                    drawGhostPreview(canvas)
                }
            }

            Page.SYMBOLS -> {
                drawTextCentered(canvas, "符号", cx, mainY, min(dp(18f), centerR * 0.52f), COLOR_CYAN, bold = true)
                drawTextCentered(canvas, "选符号 · abc 返回", cx, hintY, hintSize, COLOR_MUTED, bold = false, maxWidth = hintMaxW)
            }

            Page.DIGITS -> {
                drawTextCentered(canvas, "数字", cx, mainY, min(dp(18f), centerR * 0.52f), COLOR_CYAN, bold = true)
                drawTextCentered(canvas, "选数字 · abc 返回", cx, hintY, hintSize, COLOR_MUTED, bold = false, maxWidth = hintMaxW)
            }

            Page.MENU -> {
                drawTextCentered(canvas, "设置", cx, cy - centerR * 0.42f, min(dp(15f), centerR * 0.44f), COLOR_ACCENT, bold = true)
                val lang = if (controller.chineseEnabled) "中文" else "English"
                drawTextCentered(
                    canvas, "$lang · 灵敏 ${controller.sensitivity}",
                    cx, cy + centerR * 0.02f, min(dp(9.5f), centerR * 0.20f), COLOR_TEXT, bold = false, maxWidth = hintMaxW,
                )
                val pct = Math.round(controller.previewOpacity * 100f)
                val vib = if (controller.vibrateEnabled) "开" else "关"
                drawTextCentered(
                    canvas, "气泡 $pct% · 震动$vib",
                    cx, cy + centerR * 0.40f, min(dp(9.5f), centerR * 0.20f), COLOR_MUTED, bold = false, maxWidth = hintMaxW,
                )
            }
        }
    }

    /** Translucent preview of the currently selected outer item, drawn in the inner ring. */
    private fun drawGhostPreview(canvas: Canvas) {
        val items = controller.items
        val item = items.getOrNull(controller.outerIndex.coerceIn(0, items.lastIndex)) ?: return
        val opacity = controller.previewOpacity.coerceIn(0.05f, 1f)
        val r = centerR * 0.95f
        val accent = if (item.functionKey) COLOR_ACCENT_FUNC else COLOR_ACCENT

        paint.style = Paint.Style.FILL
        paint.color = withAlpha(accent, (255f * opacity).toInt())
        canvas.drawCircle(cx, cy, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2f)
        paint.color = withAlpha(accent, (255f * min(1f, opacity + 0.30f)).toInt())
        canvas.drawCircle(cx, cy, r, paint)

        val textAlpha = (255f * min(1f, opacity + 0.55f)).toInt()
        // While a finger is sliding on the outer letter ring, underline the letter
        // shown in the centre circle; the underline disappears as soon as the
        // finger is lifted (selection confirmed or touch cancelled).
        val slidingLetters = touchActive && !touchInner && controller.page == Page.LETTERS
        val letterY = cy - r * if (slidingLetters) 0.18f else 0.10f
        drawTextCentered(
            canvas, item.label, cx, letterY,
            min(dp(30f), r * 1.0f), withAlpha(COLOR_TEXT, textAlpha), bold = true, maxWidth = r * 1.42f,
        )
        if (slidingLetters) {
            val labelWidth = min(textPaint.measureText(item.label), r * 0.92f)
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeWidth = dp(2.6f)
            paint.color = withAlpha(COLOR_TEXT, textAlpha)
            val underlineY = cy + r * 0.28f
            canvas.drawLine(cx - labelWidth / 2f, underlineY, cx + labelWidth / 2f, underlineY, paint)
            paint.strokeCap = Paint.Cap.BUTT
        }
        val sub = if (controller.chineseEnabled) "中" else "EN"
        drawTextCentered(
            canvas, sub, cx, cy + r * if (slidingLetters) 0.60f else 0.46f,
            min(dp(9.5f), r * 0.24f), withAlpha(COLOR_MUTED, (255f * min(1f, opacity + 0.45f)).toInt()),
            bold = false, maxWidth = r * 1.0f,
        )
    }

    private fun drawTextCentered(
        canvas: Canvas,
        text: String,
        x: Float,
        centerY: Float,
        sizePx: Float,
        color: Int,
        bold: Boolean,
        maxWidth: Float = 0f,
    ) {
        var size = sizePx
        textPaint.textSize = size
        textPaint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        if (maxWidth > 0f) {
            val w = textPaint.measureText(text)
            if (w > maxWidth && w > 0f) {
                size *= maxWidth / w
                textPaint.textSize = size
            }
        }
        textPaint.color = color
        val fm = textPaint.fontMetrics
        val baseline = centerY - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, x, baseline, textPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    companion object {
        // ---- shared ring geometry (also used by OtypeoImeService to size/locate the overlay) ----
        /** Outer ring (bubble orbit) radius as a fraction of the shorter screen side. */
        const val OUTER_RADIUS_FRACTION = 0.19f
        /** Upper bound for the outer ring radius, in dp. */
        const val OUTER_RADIUS_MAX_DP = 76f
        /** Inner candidate ring radius relative to the outer ring. */
        const val INNER_RATIO = 0.62f
        /** Extra half-size around the outer ring that the overlay window must cover (dp). */
        const val RING_EXTENT_DP = 34f

        // Non-letter pages (symbols / digits / menu) show every bubble on a uniform
// ring with a gentle taper; the letter page uses drawLetterDial instead.
        const val OUTER_LIST_MAX_SCALE = 1.08f
        const val OUTER_MIN_FRAC = 0.30f
        const val OUTER_TAU = 1.6f
        const val OUTER_BASE_MAX_DP = 17f
        /** Radius of the ±2 bubbles relative to the big trio on the letter dial. */
        const val WINDOW_NEIGHBOR2_FRAC = 0.66f
        const val INNER_MAX_SCALE = 1.08f
        const val INNER_MIN_FRAC = 0.52f
        const val INNER_TAU = 2.2f
        const val INNER_BASE_MAX_DP = 15f

        /** How many labelled neighbours stay visible on each side of the selection. */
        const val WINDOW_NEIGHBORS = 2
        /** Slot hysteresis (fraction of one slot) while dragging a finger around the ring. */
        const val TOUCH_MARGIN = 0.04f

        fun outerRingRadiusPx(minScreenPx: Float, density: Float): Float =
            min(minScreenPx * OUTER_RADIUS_FRACTION, OUTER_RADIUS_MAX_DP * density)

        fun ringExtentPx(density: Float): Float = RING_EXTENT_DP * density

        private val COLOR_ACCENT = 0xFFFFC857.toInt()
        private val COLOR_ACCENT_FUNC = 0xFFFFD780.toInt()
        private val COLOR_CYAN = 0xFF4DD0E1.toInt()
        private val COLOR_PANEL = 0xE6151924.toInt()
        private val COLOR_FUNC = 0xE6242B3C.toInt()
        private val COLOR_CANDIDATE = 0xE6142733.toInt()
        private val COLOR_CENTER = 0xF210131C.toInt()
        private val COLOR_TEXT = 0xFFF4F6FA.toInt()
        private val COLOR_FUNC_TEXT = 0xFFFFE2A8.toInt()
        private val COLOR_MUTED = 0xFF9AA4B8.toInt()
        private val COLOR_WARN = 0xFFFF8A80.toInt()
        private val COLOR_DARK = 0xFF10131C.toInt()
        private val COLOR_SHIFT_ON = 0xE64A3A10.toInt()
    }
}