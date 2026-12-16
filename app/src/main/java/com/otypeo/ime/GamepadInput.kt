package com.otypeo.ime

import android.view.KeyEvent

/** Semantic controller/keyboard action produced by [GamepadKeyMapper]. */
sealed interface PadAction {
    data class RotateOuter(val delta: Int) : PadAction
    data class RotateInner(val delta: Int) : PadAction
    /** L1/R1: page candidates while the inner ring is visible, otherwise rotate the outer ring. */
    data class PageInner(val delta: Int) : PadAction
    data object ConfirmOuter : PadAction
    data object ConfirmInner : PadAction
    data object Backspace : PadAction
    data object Space : PadAction
    data object Enter : PadAction
}

/**
 * Stateless mapping from Android key events to ring actions.
 *
 * Gamepad buttons:
 *   L3 (KEYCODE_BUTTON_THUMBL) / A          -> confirm outer ring
 *   R3 (KEYCODE_BUTTON_THUMBR)              -> confirm inner ring (candidate)
 *   B                                       -> backspace
 *   X                                       -> space
 *   Y                                       -> enter
 *   D-pad                                   -> rotate outer ring by one slot
 *   L1 / R1                                 -> previous / next page of candidates
 *                                              (rotates outer ring when no candidates)
 *
 * Non-gamepad keys (handy on emulators / adb):
 *   Arrow keys -> rotate outer ring, Enter / DPAD_CENTER -> confirm outer ring
 *   PAGE_UP / PAGE_DOWN -> rotate inner ring, TAB -> confirm inner ring
 */
object GamepadKeyMapper {
    /** True for key codes that belong to the ring keyboard (used to swallow their key-up). */
    fun isRingKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_THUMBL,
        KeyEvent.KEYCODE_BUTTON_THUMBR,
        KeyEvent.KEYCODE_BUTTON_A,
        KeyEvent.KEYCODE_BUTTON_B,
        KeyEvent.KEYCODE_BUTTON_X,
        KeyEvent.KEYCODE_BUTTON_Y,
        KeyEvent.KEYCODE_BUTTON_L1,
        KeyEvent.KEYCODE_BUTTON_R1,
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_DEL,
        KeyEvent.KEYCODE_TAB,
        KeyEvent.KEYCODE_PAGE_UP,
        KeyEvent.KEYCODE_PAGE_DOWN,
        -> true

        else -> false
    }

    fun map(keyCode: Int, action: Int, repeatCount: Int): PadAction? {
        if (action != KeyEvent.ACTION_DOWN) return null
        return when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_THUMBL,
            KeyEvent.KEYCODE_BUTTON_A,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            -> if (repeatCount == 0) PadAction.ConfirmOuter else null

            KeyEvent.KEYCODE_BUTTON_THUMBR,
            KeyEvent.KEYCODE_TAB,
            -> if (repeatCount == 0) PadAction.ConfirmInner else null

            KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_DEL,
            -> PadAction.Backspace

            KeyEvent.KEYCODE_BUTTON_X -> if (repeatCount == 0) PadAction.Space else null

            KeyEvent.KEYCODE_BUTTON_Y -> if (repeatCount == 0) PadAction.Enter else null

            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP,
            -> PadAction.RotateOuter(+1)

            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_DOWN,
            -> PadAction.RotateOuter(-1)

            KeyEvent.KEYCODE_BUTTON_R1 -> PadAction.PageInner(+1)
            KeyEvent.KEYCODE_BUTTON_L1 -> PadAction.PageInner(-1)

            KeyEvent.KEYCODE_PAGE_DOWN -> PadAction.RotateInner(+1)
            KeyEvent.KEYCODE_PAGE_UP -> PadAction.RotateInner(-1)

            else -> null
        }
    }
}