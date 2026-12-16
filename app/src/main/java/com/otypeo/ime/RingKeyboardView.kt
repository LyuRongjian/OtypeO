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

    private var downHit: Hit? = null
    private var prevHatAngle = -1f

    private data class Hit(val inner: Boolean, val index: Int, val x: Float, val y: Float, val r: Float) {
        fun contains(px: Float, py: Float): Boolean {
            val dx = px - x
            val dy = py - y
            val rr = r * 1.25f
            return dx * dx + dy * dy <= rr * rr
        }
    }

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
        val r = outerR + dp(34f)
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
                downHit = hitTest(event.x, event.y)
                return downHit != null
            }

            MotionEvent.ACTION_UP -> {
                val hit = downHit
                downHit = null
                if (hit != null && hit.contains(event.x, event.y)) {
                    if (hit.inner) {
                        controller.selectInner(hit.index)
                        confirmInner()
                    } else {
                        controller.selectOuter(hit.index)
                        confirmOuter()
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                downHit = null
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun hitTest(px: Float, py: Float): Hit? {
        if (controller.innerVisible) {
            val cands = controller.candidates
            val n = cands.size
            val ir = innerBubbleRadius()
            for (i in 0 until n) {
                val a = Math.toRadians(-90.0 + i * 360.0 / n)
                val x = cx + innerR * cos(a).toFloat()
                val y = cy + innerR * sin(a).toFloat()
                val hit = Hit(true, i, x, y, ir)
                if (hit.contains(px, py)) return hit
            }
        }
        val items = controller.items
        val n = items.size
        val or = outerBubbleRadius(n)
        for (i in 0 until n) {
            val a = Math.toRadians(-90.0 + i * 360.0 / n)
            val x = cx + outerR * cos(a).toFloat()
            val y = cy + outerR * sin(a).toFloat()
            val hit = Hit(false, i, x, y, or)
            if (hit.contains(px, py)) return hit
        }
        return null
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
        outerR = min(unit * 0.335f, dp(200f))
        innerR = outerR * 0.56f
        centerR = innerR - innerBubbleRadius() - dp(5f)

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
        val maxR = outerR + dp(34f)
        val pad = dp(4f)
        val minX = maxR + pad
        val maxX = w - maxR - pad
        val minY = maxR + pad
        val maxY = h - maxR - pad
        cx = if (maxX >= minX) px.coerceIn(minX, maxX) else w / 2f
        cy = if (maxY >= minY) py.coerceIn(minY, maxY) else h / 2f
    }

    private fun outerBubbleRadius(n: Int): Float {
        if (n <= 0) return dp(12f)
        val spacing = (2.0 * Math.PI * outerR / n).toFloat()
        return min(spacing * 0.46f, dp(30f))
    }

    private fun innerBubbleRadius(): Float {
        val spacing = (2.0 * Math.PI * innerR / ChineseEngine.DEFAULT_LIMIT).toFloat()
        return min(spacing * 0.46f, dp(18f))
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

        drawBackdrop(canvas)
        drawOuterRing(canvas, bounce)
        drawInnerRing(canvas, bounce)
        drawCenter(canvas)

        if (bounce > 0f) postInvalidateOnAnimation()
    }

    private fun drawBackdrop(canvas: Canvas) {
        val haloR = outerR + dp(56f)
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx, cy, haloR,
            intArrayOf(0xA60A0D16.toInt(), 0x590A0D16.toInt(), 0x000A0D16),
            floatArrayOf(0.60f, 0.86f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, haloR, paint)
        paint.shader = null

        // Slightly darker band behind the outer bubbles for contrast.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(64f)
        paint.color = 0x380A0D16
        canvas.drawCircle(cx, cy, outerR, paint)

        // Ring tracks.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.5f)
        paint.color = 0x30FFFFFF
        canvas.drawCircle(cx, cy, outerR, paint)
    }

    private fun drawOuterRing(canvas: Canvas, bounce: Float) {
        val items = controller.items
        val n = items.size
        if (n == 0) return
        val step = 360.0 / n
        val br = outerBubbleRadius(n)
        val shiftActive = controller.page == Page.LETTERS && controller.shift

        for (i in 0 until n) {
            val a = Math.toRadians(-90.0 + i * step)
            val x = cx + outerR * cos(a).toFloat()
            val y = cy + outerR * sin(a).toFloat()
            val item = items[i]
            val selected = i == controller.outerIndex
            val b = if (!bounceInner && bounceIndex == i) bounce else 0f

            var fill = if (item.functionKey) COLOR_FUNC else COLOR_PANEL
            var textColor = if (item.functionKey) COLOR_FUNC_TEXT else COLOR_TEXT
            if (item.action == RingAction.SHIFT && shiftActive && !selected) {
                fill = COLOR_SHIFT_ON
                textColor = COLOR_ACCENT
            }
            drawBubble(
                canvas = canvas, x = x, y = y, radius = br, label = item.label,
                selected = selected, bounce = b,
                fill = fill, selectedFill = if (item.functionKey) COLOR_ACCENT_FUNC else COLOR_ACCENT,
                textColor = textColor, selectedTextColor = COLOR_DARK,
            )
        }
    }

    private fun drawInnerRing(canvas: Canvas, bounce: Float) {
        if (!controller.innerVisible) return
        val cands = controller.candidates
        val n = cands.size
        if (n == 0) return
        val step = 360.0 / n
        val br = innerBubbleRadius()

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.5f)
        paint.color = 0x404DD0E1
        canvas.drawCircle(cx, cy, innerR, paint)

        for (i in 0 until n) {
            val a = Math.toRadians(-90.0 + i * step)
            val x = cx + innerR * cos(a).toFloat()
            val y = cy + innerR * sin(a).toFloat()
            val selected = i == controller.innerIndex
            val b = if (bounceInner && bounceIndex == i) bounce else 0f
            drawBubble(
                canvas = canvas, x = x, y = y, radius = br, label = cands[i],
                selected = selected, bounce = b,
                fill = COLOR_CANDIDATE, selectedFill = COLOR_CYAN,
                textColor = COLOR_TEXT, selectedTextColor = COLOR_DARK,
            )
        }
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
    ) {
        val r = radius * (1f + 0.10f * bounce) + if (selected) dp(1.5f) else 0f

        if (selected) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(3f)
            paint.color = withAlpha(selectedFill, 0x66)
            canvas.drawCircle(x, y, r + dp(4.5f), paint)
        }

        paint.style = Paint.Style.FILL
        paint.color = if (selected) selectedFill else fill
        canvas.drawCircle(x, y, r, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        paint.color = if (selected) 0x00000000 else 0x38FFFFFF
        canvas.drawCircle(x, y, r, paint)

        // Auto-fit label: measure at 100px then scale down to the bubble.
        val typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        textPaint.typeface = typeface
        textPaint.textSize = 100f
        val measured = textPaint.measureText(label).coerceAtLeast(1f)
        val byWidth = r * 1.62f * 100f / measured
        val textSize = min(r * 1.05f, byWidth)
        drawTextCentered(canvas, label, x, y, textSize, if (selected) selectedTextColor else textColor, selected)
    }

    private fun drawCenter(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.color = COLOR_CENTER
        canvas.drawCircle(cx, cy, centerR, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.5f)
        paint.color = 0x40FFFFFF
        canvas.drawCircle(cx, cy, centerR, paint)

        when (controller.page) {
            Page.LETTERS -> {
                if (controller.isComposing) {
                    val display = controller.composing
                    val size = min(dp(22f), centerR * 1.55f / max(1, display.length))
                    drawTextCentered(canvas, display, cx, cy - dp(8f), size, COLOR_ACCENT, bold = true)
                    if (controller.candidates.isEmpty()) {
                        drawTextCentered(canvas, "无候选 · B 删除", cx, cy + dp(21f), dp(9f), COLOR_WARN, bold = false)
                    } else {
                        drawTextCentered(canvas, "右摇杆选字 · 按下确认", cx, cy + dp(21f), dp(8.5f), COLOR_MUTED, bold = false)
                    }
                } else {
                    val label = if (controller.chineseEnabled) "中" else "EN"
                    drawTextCentered(canvas, label, cx, cy - dp(7f), dp(24f), COLOR_ACCENT, bold = true)
                    drawTextCentered(canvas, "左摇杆选择 · 按下确认", cx, cy + dp(22f), dp(8.5f), COLOR_MUTED, bold = false)
                }
            }

            Page.SYMBOLS -> {
                drawTextCentered(canvas, "符号", cx, cy - dp(8f), dp(18f), COLOR_CYAN, bold = true)
                drawTextCentered(canvas, "选符号 · abc 返回", cx, cy + dp(19f), dp(8.5f), COLOR_MUTED, bold = false)
            }

            Page.DIGITS -> {
                drawTextCentered(canvas, "数字", cx, cy - dp(8f), dp(18f), COLOR_CYAN, bold = true)
                drawTextCentered(canvas, "选数字 · abc 返回", cx, cy + dp(19f), dp(8.5f), COLOR_MUTED, bold = false)
            }

            Page.MENU -> {
                drawTextCentered(canvas, "设置", cx, cy - dp(17f), dp(15f), COLOR_ACCENT, bold = true)
                val lang = if (controller.chineseEnabled) "中文" else "English"
                drawTextCentered(canvas, "$lang · 灵敏 ${controller.sensitivity}", cx, cy + dp(2f), dp(9.5f), COLOR_TEXT, bold = false)
                drawTextCentered(
                    canvas, "震动 ${if (controller.vibrateEnabled) "开" else "关"}",
                    cx, cy + dp(17f), dp(9.5f), COLOR_MUTED, bold = false,
                )
            }
        }
    }

    private fun drawTextCentered(canvas: Canvas, text: String, x: Float, centerY: Float, sizePx: Float, color: Int, bold: Boolean) {
        textPaint.textSize = sizePx
        textPaint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        textPaint.color = color
        val fm = textPaint.fontMetrics
        val baseline = centerY - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, x, baseline, textPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    companion object {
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