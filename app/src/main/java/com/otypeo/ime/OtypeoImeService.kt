package com.otypeo.ime

import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/**
 * OtypeO input method service.
 *
 * The framework IME window is kept invisible and tiny (1x1 px) so it never
 * resizes or hides the app underneath. The ring itself is drawn by a
 * full-screen, transparent overlay window (TYPE_APPLICATION_OVERLAY) that is
 * focusable, which is what lets it receive gamepad key and joystick events
 * while still committing text through this service's InputConnection.
 *
 * If the "display over other apps" permission has not been granted yet, the
 * service falls back to drawing the ring inside the IME window itself.
 */
class OtypeoImeService : InputMethodService() {

    private enum class HostMode { INLINE, OVERLAY }

    private var hostMode: HostMode? = null
    private var keyboard: RingKeyboardView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var cursorScreenX = Float.NaN
    private var cursorScreenY = Float.NaN
    private var engine: ChineseEngine? = null
    private var engineLoading = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private val windowManager by lazy { getSystemService(WindowManager::class.java) }

    /** Delay to ignore transient focus hand-offs before treating focus loss as real. */
    private val focusLossCheck = Runnable {
        val v = keyboard ?: return@Runnable
        if (hostMode == HostMode.OVERLAY && v.parent != null && !v.hasWindowFocus()) {
            hideRingKeyboard()
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        applyPrefsToController()
    }

    private val systemUiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == null) return
            if (hostMode == HostMode.OVERLAY && keyboard?.parent != null) {
                hideRingKeyboard()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        val uiFilter = IntentFilter().apply {
            addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemUiReceiver, uiFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(systemUiReceiver, uiFilter)
        }
        configureWindow()
        loadEngineAsync()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(focusLossCheck)
        try {
            unregisterReceiver(systemUiReceiver)
        } catch (_: Throwable) {
        }
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        removeOverlay()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val wantOverlay = canDrawOverlay()
        val v = RingKeyboardView(this)
        keyboard = v
        applyPrefsToController()
        v.controller.setEngine(engine)
        v.onCommand = { commands -> executeCommands(commands) }
        v.onSettingsChanged = {
            persistSettings()
            positionOverlay()
        }
        v.onBackRequested = {
            requestHideSelf(0)
        }
        v.onOutsideTouch = {
            if (hostMode == HostMode.OVERLAY) hideRingKeyboard()
        }
        v.onWindowFocus = { hasFocus ->
            mainHandler.removeCallbacks(focusLossCheck)
            if (!hasFocus && hostMode == HostMode.OVERLAY) {
                mainHandler.postDelayed(focusLossCheck, 80L)
            }
        }

        if (wantOverlay) {
            hostMode = HostMode.OVERLAY
            // The real UI lives in the overlay window; the IME window stays 1x1.
            return View(this)
        }
        hostMode = HostMode.INLINE
        return v
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        ensureHostMode()
        configureWindow()
        val v = keyboard ?: return
        refreshControllerFromPrefs()
        if (hostMode == HostMode.OVERLAY && v.parent != null) {
            // The ring is already up (e.g. re-entering the same field); keep state.
            requestCursorUpdates()
            return
        }
        v.controller.reset()
        v.clearCursor()
        cursorScreenX = Float.NaN
        cursorScreenY = Float.NaN
        if (hostMode == HostMode.OVERLAY) {
            showOverlay()
        } else {
            v.requestFocus()
        }
        requestCursorUpdates()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        configureWindow()
        if (hostMode == HostMode.OVERLAY) {
            showOverlay()
        } else {
            keyboard?.requestFocus()
        }
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        removeOverlay()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        keyboard?.controller?.reset()
        keyboard?.clearCursor()
        removeOverlay()
    }

    override fun onFinishInput() {
        super.onFinishInput()
        keyboard?.controller?.reset()
        keyboard?.clearCursor()
        removeOverlay()
    }

    override fun hideWindow() {
        removeOverlay()
        super.hideWindow()
    }

    /** Always show our input view, even when a gamepad/keyboard is connected. */
    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean = true

    override fun onEvaluateInputViewShown(): Boolean = true

    /** Never enter the framework's fullscreen extract mode; we draw our own overlay. */
    override fun onEvaluateFullscreenMode(): Boolean = false

    // ------------------------------------------------------------------ host / window setup

    private fun canDrawOverlay(): Boolean = Settings.canDrawOverlays(this)

    /** Re-evaluates which window hosts the ring (permission may be granted at runtime). */
    private fun ensureHostMode() {
        val wantOverlay = canDrawOverlay()
        val current = hostMode
        if (current == null || (wantOverlay && current != HostMode.OVERLAY) || (!wantOverlay && current != HostMode.INLINE)) {
            removeOverlay()
            keyboard = null
            val newView = onCreateInputView()
            setInputView(newView)
            configureWindow()
        }
    }

    private fun configureWindow() {
        val dialog: Dialog = window ?: return
        val w: Window = dialog.window ?: return
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)

        val lp = w.attributes
        lp.flags = lp.flags or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (hostMode == HostMode.OVERLAY) {
            // Tiny invisible IME window: keeps the session alive without affecting layout.
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            lp.width = 1
            lp.height = 1
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = 0
            lp.y = 0
        } else {
            // No overlay permission yet: draw the ring inside the IME window itself.
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = 0
            lp.y = 0
        }
        lp.dimAmount = 0f
        w.attributes = lp
        w.setLayout(lp.width, lp.height)
    }

    /** Half-size of the square overlay window, matching RingKeyboardView geometry. */
    private fun overlayRadiusPx(): Float {
        val dm = resources.displayMetrics
        val v = keyboard
        val outerR = RingKeyboardView.outerRingRadiusPx(
            minOf(dm.widthPixels, dm.heightPixels).toFloat(),
            dm.density,
            v?.controller?.largeText ?: false,
        )
        return outerR + RingKeyboardView.ringExtentPx(dm.density)
    }

    private fun positionOverlay() {
        val lp = overlayParams ?: return
        val v = keyboard ?: return
        if (v.parent == null) return
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toFloat()
        val sh = dm.heightPixels.toFloat()
        val r = overlayRadiusPx()
        var targetX = cursorScreenX
        var targetY = cursorScreenY
        if (targetX.isNaN() || targetY.isNaN()) {
            targetX = sw / 2f
            targetY = sh * 0.55f
        }
        val cx = targetX.coerceIn(r, maxOf(r, sw - r))
        val cy = targetY.coerceIn(r, maxOf(r, sh - r))
        val newX = (cx - r).toInt()
        val newY = (cy - r).toInt()
        val side = (r * 2f).toInt()
        if (lp.x == newX && lp.y == newY && lp.width == side && lp.height == side) return
        lp.x = newX
        lp.y = newY
        lp.width = side
        lp.height = side
        try {
            windowManager.updateViewLayout(v, lp)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to move ring overlay", t)
        }
    }

    private fun showOverlay() {
        val v = keyboard ?: return
        if (hostMode != HostMode.OVERLAY) return
        if (v.parent != null) return
        if (!canDrawOverlay()) return
        val r = overlayRadiusPx()
        val side = (r * 2f).toInt()
        // FLAG_ALT_FOCUSABLE_IM is the key to keeping the IME session alive:
        //  1. WMS still gives this focusable overlay key/joystick focus (so the ring
        //     receives gamepad events, including analog stick MotionEvents).
        //  2. WindowManager.LayoutParams.mayUseInputMethod(flags) returns false, so
        //     the overlay's ViewRootImpl does NOT report WINDOW_FOCUS_GAIN to IMMS.
        //     IMMS therefore keeps the app as the active editor and never finishes
        //     our input connection; IME insets stay hidden so the app is untouched.
        val lp = WindowManager.LayoutParams(
            side,
            side,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            title = "OtypeO Ring"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toFloat()
        val sh = dm.heightPixels.toFloat()
        var targetX = cursorScreenX
        var targetY = cursorScreenY
        if (targetX.isNaN() || targetY.isNaN()) {
            targetX = sw / 2f
            targetY = sh * 0.55f
        }
        lp.x = (targetX.coerceIn(r, maxOf(r, sw - r)) - r).toInt()
        lp.y = (targetY.coerceIn(r, maxOf(r, sh - r)) - r).toInt()
        try {
            windowManager.addView(v, lp)
            overlayParams = lp
            v.requestFocus()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to add ring overlay", t)
        }
    }

    private fun removeOverlay() {
        mainHandler.removeCallbacks(focusLossCheck)
        overlayParams = null
        val v = keyboard ?: return
        if (v.parent == null) return
        try {
            windowManager.removeViewImmediate(v)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to remove ring overlay", t)
        }
    }

    /** Hides the ring when the screen focus leaves the keyboard/client (e.g. Home, app switch, lock). */
    private fun hideRingKeyboard() {
        mainHandler.removeCallbacks(focusLossCheck)
        keyboard?.controller?.reset()
        keyboard?.clearCursor()
        removeOverlay()
        requestHideSelf(0)
    }

    /**
     * Fallback-mode only: confine the IME's touchable region to the ring.
     */
    override fun onComputeInsets(outInsets: InputMethodService.Insets) {
        super.onComputeInsets(outInsets)
        val v = keyboard
        if (hostMode == HostMode.INLINE && v != null && v.width > 0 && v.height > 0) {
            val rect = v.touchableRect()
            outInsets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION
            outInsets.touchableRegion.set(
                rect.left.toInt(),
                rect.top.toInt(),
                rect.right.toInt(),
                rect.bottom.toInt(),
            )
        }
    }

    // ------------------------------------------------------------------ cursor tracking

    private fun requestCursorUpdates() {
        val ic = currentInputConnection ?: return
        ic.requestCursorUpdates(
            InputConnection.CURSOR_UPDATE_MONITOR or InputConnection.CURSOR_UPDATE_IMMEDIATE,
        )
    }

    override fun onUpdateCursorAnchorInfo(cursorAnchorInfo: CursorAnchorInfo?) {
        super.onUpdateCursorAnchorInfo(cursorAnchorInfo)
        val info = cursorAnchorInfo ?: return
        val v = keyboard ?: return
        val x = info.insertionMarkerHorizontal
        if (x.isNaN()) return
        // Prefer the vertical middle of the cursor marker so the ring is centered on
        // the caret's line; fall back to the baseline if top/bottom are unavailable.
        val top = info.insertionMarkerTop
        val bottom = info.insertionMarkerBottom
        val markerHeight = if (!top.isNaN() && !bottom.isNaN() && bottom > top) bottom - top else 0f
        val y = if (markerHeight > 0f) (top + bottom) / 2f else info.insertionMarkerBaseline
        if (y.isNaN()) return
        // Place the ring's centre two character widths after the last character
        // (i.e. two widths past the caret) so the ring doesn't sit on the text.
        // Use an actual glyph bound when the editor reports one for composing text;
        // otherwise derive one CJK character advance from the caret height
        // (marker height ≈ 1.33 × em, so glyph width ≈ height × 0.75).
        var charWidth = 0f
        val compStart = info.composingTextStart
        val comp = info.composingText
        if (compStart >= 0 && !comp.isNullOrEmpty()) {
            val glyph = info.getCharacterBounds(compStart + comp.length - 1)
            if (glyph != null && glyph.width() > 0f) charWidth = glyph.width()
        }
        if (charWidth <= 0f && markerHeight > 0f) charWidth = markerHeight * 0.75f
        if (charWidth <= 0f) charWidth = 16f * resources.displayMetrics.scaledDensity
        val ringX = x + 2f * charWidth
        val pts = floatArrayOf(ringX, y)
        info.matrix.mapPoints(pts)
        cursorScreenX = pts[0]
        cursorScreenY = pts[1]
        v.setCursorOnScreen(pts[0], pts[1])
        if (hostMode == HostMode.OVERLAY) {
            positionOverlay()
            v.invalidate()
        }
    }

    // ------------------------------------------------------------------ keys

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val v = keyboard
        if (v != null && event != null && v.handleKeyEvent(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && GamepadKeyMapper.isRingKey(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    // ------------------------------------------------------------------ commands

    private fun executeCommands(commands: List<Command>) {
        val ic = currentInputConnection
        if (ic == null) {
            Log.w(TAG, "executeCommands: no InputConnection (${commands.size} commands dropped)")
            return
        }
        for (command in commands) {
            when (command) {
                is Command.Commit -> ic.commitText(command.text, 1)
                Command.DeleteBackward -> deleteBackward(ic)
                Command.Enter -> performEnter(ic)
                Command.Hide -> requestHideSelf(0)
            }
        }
    }

    private fun deleteBackward(ic: InputConnection) {
        if (!ic.deleteSurroundingText(1, 0)) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
        }
    }

    private fun performEnter(ic: InputConnection) {
        val ei = currentInputEditorInfo
        val inputType = ei?.inputType ?: 0
        val isText = (inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT
        val multiLine = isText && (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        val action = ei?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_UNSPECIFIED
        when {
            multiLine -> ic.commitText("\n", 1)
            action != EditorInfo.IME_ACTION_UNSPECIFIED && action != EditorInfo.IME_ACTION_NONE ->
                ic.performEditorAction(action)

            else -> {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
        }
    }

    // ------------------------------------------------------------------ settings

    private fun persistSettings() {
        val c = keyboard?.controller ?: return
        prefs.edit()
            .putBoolean(Prefs.KEY_CHINESE, c.chineseEnabled)
            .putInt(Prefs.KEY_SENSITIVITY, c.sensitivity)
            .putBoolean(Prefs.KEY_VIBRATE, c.vibrateEnabled)
            .putInt(Prefs.KEY_PREVIEW_OPACITY, Math.round(c.previewOpacity * 100f))
            .putBoolean(Prefs.KEY_LARGE_TEXT, c.largeText)
            .apply()
    }

    private fun refreshControllerFromPrefs() {
        val v = keyboard ?: return
        v.controller.applySettings(
            chinese = prefs.getBoolean(Prefs.KEY_CHINESE, true),
            newSensitivity = prefs.getInt(Prefs.KEY_SENSITIVITY, 2),
            vibrate = prefs.getBoolean(Prefs.KEY_VIBRATE, true),
            newPreviewOpacity = prefs.getInt(
                Prefs.KEY_PREVIEW_OPACITY,
                Math.round(RingController.DEFAULT_PREVIEW_OPACITY * 100f),
            ) / 100f,
            newLargeText = prefs.getBoolean(Prefs.KEY_LARGE_TEXT, false),
        )
    }

    private fun applyPrefsToController() {
        refreshControllerFromPrefs()
        keyboard?.invalidate()
        positionOverlay()
    }

    // ------------------------------------------------------------------ dictionary

    private fun loadEngineAsync() {
        if (engine != null || engineLoading) return
        engineLoading = true
        Thread({
            var loaded: ChineseEngine? = null
            try {
                assets.open("dict.txt").bufferedReader(Charsets.UTF_8).use { reader ->
                    loaded = ChineseEngine.load(reader)
                }
            } catch (_: Throwable) {
                loaded = null
            }
            val result = loaded
            mainHandler.post {
                engineLoading = false
                engine = result
                val v = keyboard
                if (v != null) {
                    v.controller.setEngine(result)
                    v.invalidate()
                }
            }
        }, "otypeo-dict-loader").start()
    }

    companion object {
        private const val TAG = "OtypeO"
    }
}