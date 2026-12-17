package com.otypeo.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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

    /** Asks the service to hide the keyboard when a touch starts outside the overlay window. */
    var onOutsideTouch: (() -> Unit)? = null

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
            MotionEvent.ACTION_OUTSIDE -> {
                onOutsideTouch?.invoke()
                return false
            }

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
                // Prefer an actual bubble hit so touching the inner half of an outer
                // letter still counts as the outer ring when candidates are visible.
                val outerHit = bubbleAt(x, y, false)
                val innerHit = if (controller.innerVisible) bubbleAt(x, y, true) else -1
                touchInner = when {
                    outerHit >= 0 && innerHit < 0 -> false
                    innerHit >= 0 && outerHit < 0 -> true
                    else -> controller.innerVisible && r < boundary
                }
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
        outerR = outerRingRadiusPx(unit, density, controller.largeText)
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

    /** Draws the outer ring; returns true while the non-letter selection morph is still running. */
    private fun drawOuterRing(canvas: Canvas, bounce: Float, now: Long): Boolean {
        val items = controller.items
        val n = items.size
        if (n == 0) return false

        val sel = controller.outerIndex
        if (controller.page == Page.LETTERS && n >= 6) {
            drawLetterDial(canvas, bounce, items, n, sel)
            return false
        }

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
            val x = cx + outerR * cos(a).toFloat()
            val y = cy + outerR * sin(a).toFloat()
            val item = items[i]
            val b = if (!bounceInner && bounceIndex == i) bounce else 0f
            val scale = currentSize(
                i, n, sel, outerMorphFrom, outerMorphTo, t,
                OUTER_LIST_MAX_SCALE, OUTER_MIN_FRAC, OUTER_TAU,
            )
            val radius = base * scale
            val dim = (0.86f + 0.14f * (scale / OUTER_LIST_MAX_SCALE)).coerceIn(0.86f, 1f)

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
     * Letter dial: the selected slot and its ±2 neighbours are spread out on the
     * orbit (0°, ±21°, ±41°) so the three big bubbles (selected + immediate
     * neighbours) have room to grow; the 25 hidden slots are packed as compact
     * semi-transparent yellow labels on the same orbit, outlined for contrast.
     */
    private fun drawLetterDial(canvas: Canvas, bounce: Float, items: List<RingItem>, n: Int, sel: Int) {
        val step = 360.0 / n
        val baseAngle = -90.0 + sel * step
        val offset = (0 until n).map { RingMath.windowOffsetDeg(it, n) }
        val bigR = letterBigBubbleRadius()
        val smallR = bigR * WINDOW_NEIGHBOR2_FRAC

        // Hidden slots: readable yellow labels, outlined for light backgrounds,
        // auto-fitted to the available arc between neighbouring labels.
        val labelScale = if (controller.largeText) 1.22f else 1f
        val hiddenTextSize = min(dp(13f) * labelScale, outerR * 0.145f * labelScale)
        val hiddenTextColor = withAlpha(COLOR_ACCENT, 0xE6)
        val hiddenCount = max(1, n - 5)
        val hiddenStepDeg = (360f - 2f * RingMath.WINDOW_SPREAD_2) / hiddenCount
        val hiddenArcPx = outerR * Math.toRadians(hiddenStepDeg.toDouble()).toFloat()
        val hiddenMaxWidth = min(outerR * 0.55f, hiddenArcPx * 0.82f)
        for (u in 3 until n - 2) {
            val i = RingMath.floorModIndex(sel + u, n)
            val a = Math.toRadians(baseAngle + offset[u])
            drawTextCentered(
                canvas = canvas,
                text = items[i].label,
                x = cx + outerR * cos(a).toFloat(),
                centerY = cy + outerR * sin(a).toFloat(),
                sizePx = hiddenTextSize,
                color = hiddenTextColor,
                bold = true,
                maxWidth = hiddenMaxWidth,
                // Dark outline keeps yellow labels legible on white/light backgrounds
                // while staying invisible on dark backgrounds (no gray halo/backing).
                outlineColor = TEXT_OUTLINE,
                outlineWidth = hiddenTextSize * 0.14f,
            )
        }

        // Draw the ±2 bubbles first, then the ±1 neighbours, then the selected one on top.
        val drawOrder = intArrayOf(n - 2, 2, n - 1, 1, 0)
        for (u in drawOrder) {
            val i = RingMath.floorModIndex(sel + u, n)
            val a = Math.toRadians(baseAngle + offset[u])
            val x = cx + outerR * cos(a).toFloat()
            val y = cy + outerR * sin(a).toFloat()
            val item = items[i]
            val selected = u == 0
            val radius = if (u == 2 || u == n - 2) smallR else bigR
            val b = if (!bounceInner && bounceIndex == i) bounce else 0f

            var fill = if (item.functionKey) COLOR_FUNC else COLOR_PANEL
            var textColor = if (item.functionKey) COLOR_FUNC_TEXT else COLOR_TEXT
            if (item.action == RingAction.SHIFT && controller.shift && !selected) {
                fill = COLOR_SHIFT_ON
                textColor = COLOR_ACCENT
            }
            drawBubble(
                canvas = canvas, x = x, y = y, radius = radius, label = item.label,
                selected = selected, bounce = b,
                fill = fill, selectedFill = if (item.functionKey) COLOR_ACCENT_FUNC else COLOR_ACCENT,
                textColor = textColor, selectedTextColor = COLOR_DARK,
                alpha = if (selected || u == 1 || u == n - 1) 1f else 0.88f,
            )
        }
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

        val order = (0 until n).sortedByDescending { slotDistance(it, sel, n) }
        for (i in order) {
            if (i == sel) continue
            val a = Math.toRadians(-90.0 + i * step)
            val x = cx + innerR * cos(a).toFloat()
            val y = cy + innerR * sin(a).toFloat()
            val b = if (bounceInner && bounceIndex == i) bounce else 0f
            val scale = currentSize(
                i, n, sel, innerMorphFrom, innerMorphTo, t,
                INNER_MAX_SCALE, INNER_MIN_FRAC, INNER_TAU,
            )
            val radius = base * scale
            val dim = (0.58f + 0.42f * (scale / INNER_MAX_SCALE)).coerceIn(0.58f, 1f)
            drawBubble(
                canvas = canvas, x = x, y = y, radius = radius, label = cands[i],
                selected = false, bounce = b,
                fill = COLOR_CANDIDATE, selectedFill = COLOR_CYAN,
                textColor = COLOR_TEXT, selectedTextColor = COLOR_DARK,
                alpha = dim,
            )
        }
        run {
            val i = sel
            val a = Math.toRadians(-90.0 + i * step)
            val x = cx + innerR * cos(a).toFloat()
            val y = cy + innerR * sin(a).toFloat()
            val b = if (bounceInner && bounceIndex == i) bounce else 0f
            drawBubble(
                canvas = canvas, x = x, y = y, radius = base * INNER_MAX_SCALE, label = cands[i],
                selected = true, bounce = b,
                fill = COLOR_CANDIDATE, selectedFill = COLOR_CYAN,
                textColor = COLOR_TEXT, selectedTextColor = COLOR_DARK,
                alpha = 1f,
            )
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
        val centerTextScale = if (controller.largeText) 1.18f else 1f

        when (controller.page) {
            Page.LETTERS -> {
                // While the finger is sliding on the outer ring, always preview the
                // touched letter (with underline) in the centre — even when a pinyin
                // composition / candidate page is currently shown there.
                if (touchActive && !touchInner) {
                    drawGhostPreview(canvas)
                } else if (controller.isComposing) {
                    val display = controller.composing
                    val pages = controller.innerPageCount
                    if (controller.candidates.isEmpty()) {
                        val size = min(dp(22f) * centerTextScale, centerR * 1.5f / max(1, display.length))
                        drawTextCentered(canvas, display, cx, mainY, size, COLOR_ACCENT, bold = true, maxWidth = hintMaxW)
                        drawTextCentered(canvas, "无候选 · B 删除", cx, hintY, hintSize, COLOR_WARN, bold = false, maxWidth = hintMaxW)
                    } else if (pages > 1) {
                        // Paged candidates: pinyin on top, page badge + flip hints below.
                        val size = min(dp(19f) * centerTextScale, centerR * 1.35f / max(1, display.length))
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
                        val size = min(dp(22f) * centerTextScale, centerR * 1.5f / max(1, display.length))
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
        val letterScale = if (controller.largeText) 1.18f else 1f
        val letterSize = min(dp(30f) * letterScale, r * 1.0f)
        drawTextCentered(
            canvas, item.label, cx, letterY, letterSize,
            withAlpha(COLOR_TEXT, textAlpha), bold = true, maxWidth = r * 1.42f,
            outlineColor = TEXT_OUTLINE,
            outlineWidth = letterSize * 0.10f,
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
        val subSize = min(dp(9.5f), r * 0.24f)
        drawTextCentered(
            canvas, sub, cx, cy + r * if (slidingLetters) 0.60f else 0.46f,
            subSize, withAlpha(COLOR_MUTED, (255f * min(1f, opacity + 0.45f)).toInt()),
            bold = false, maxWidth = r * 1.0f,
            outlineColor = TEXT_OUTLINE,
            outlineWidth = subSize * 0.12f,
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
        outlineColor: Int = 0,
        outlineWidth: Float = 0f,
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
        val fm = textPaint.fontMetrics
        val baseline = centerY - (fm.ascent + fm.descent) / 2f
        if (outlineColor != 0 && outlineWidth > 0f) {
            val outlineScale = if (sizePx > 0f) size / sizePx else 1f
            textPaint.style = Paint.Style.STROKE
            textPaint.strokeJoin = Paint.Join.ROUND
            textPaint.strokeWidth = outlineWidth * outlineScale
            textPaint.color = outlineColor
            canvas.drawText(text, x, baseline, textPaint)
        }
        textPaint.style = Paint.Style.FILL
        textPaint.strokeWidth = 0f
        textPaint.color = color
        canvas.drawText(text, x, baseline, textPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    companion object {
        // ---- shared ring geometry (also used by OtypeoImeService to size/locate the overlay) ----
        /** Outer ring (bubble orbit) radius as a fraction of the shorter screen side. */
        const val OUTER_RADIUS_FRACTION = 0.22f
        /** Upper bound for the outer ring radius, in dp. */
        const val OUTER_RADIUS_MAX_DP = 88f
        /** Extra scale applied to the ring in large-text mode. */
        const val LARGE_TEXT_RADIUS_SCALE = 1.14f
        /** Inner candidate ring radius relative to the outer ring. */
        const val INNER_RATIO = 0.62f
        /** Extra half-size around the outer ring that the overlay window must cover (dp). */
        const val RING_EXTENT_DP = 34f

        // Non-letter pages (symbols / digits / menu) show every bubble on a uniform
// ring with a gentle taper; the letter page uses drawLetterDial instead.
        const val OUTER_LIST_MAX_SCALE = 1.08f
        const val OUTER_MIN_FRAC = 0.78f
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

        fun outerRingRadiusPx(minScreenPx: Float, density: Float, largeText: Boolean = false): Float {
            val base = min(minScreenPx * OUTER_RADIUS_FRACTION, OUTER_RADIUS_MAX_DP * density)
            return if (largeText) base * LARGE_TEXT_RADIUS_SCALE else base
        }

        fun ringExtentPx(density: Float): Float = RING_EXTENT_DP * density

        private val COLOR_ACCENT = 0xFFFFC857.toInt()
        private val COLOR_ACCENT_FUNC = 0xFFFFD780.toInt()
        private val TEXT_OUTLINE = 0xE61A1710.toInt()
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