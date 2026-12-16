package com.otypeo.ime

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GamepadKeyMapperTest {

    @Test
    fun stickClicksConfirmTheirRings() {
        assertEquals(PadAction.ConfirmOuter, GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.ACTION_DOWN, 0))
        assertEquals(PadAction.ConfirmOuter, GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_DOWN, 0))
        assertEquals(PadAction.ConfirmInner, GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_THUMBR, KeyEvent.ACTION_DOWN, 0))
    }

    @Test
    fun keyUpAndRepeatsAreIgnoredForConfirmations() {
        assertNull(GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.ACTION_UP, 0))
        assertNull(GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.ACTION_DOWN, 1))
        assertNull(GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_THUMBR, KeyEvent.ACTION_DOWN, 2))
    }

    @Test
    fun faceButtonsMapToEditingShorts() {
        assertEquals(PadAction.Backspace, GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_B, KeyEvent.ACTION_DOWN, 0))
        assertEquals(PadAction.Space, GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_X, KeyEvent.ACTION_DOWN, 0))
        assertEquals(PadAction.Enter, GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.ACTION_DOWN, 0))
    }

    @Test
    fun dpadAndKeyboardFallbacksRotateRings() {
        assertEquals(PadAction.RotateOuter(1), GamepadKeyMapper.map(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.ACTION_DOWN, 0))
        assertEquals(PadAction.RotateOuter(-1), GamepadKeyMapper.map(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_DOWN, 0))
        // held d-pad key repeats are allowed for rotation
        assertEquals(PadAction.RotateOuter(1), GamepadKeyMapper.map(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.ACTION_DOWN, 3))
        assertEquals(PadAction.RotateInner(1), GamepadKeyMapper.map(KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.ACTION_DOWN, 0))
        assertEquals(PadAction.RotateInner(-1), GamepadKeyMapper.map(KeyEvent.KEYCODE_PAGE_UP, KeyEvent.ACTION_DOWN, 0))
        assertEquals(PadAction.ConfirmInner, GamepadKeyMapper.map(KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN, 0))
        // Shoulder buttons page candidate pages (outer rotation fallback happens in the view).
        assertEquals(PadAction.PageInner(1), GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.ACTION_DOWN, 0))
        assertEquals(PadAction.PageInner(-1), GamepadKeyMapper.map(KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.ACTION_DOWN, 0))
    }

    @Test
    fun ringKeysAreDistinguishedFromSystemKeys() {
        assertTrue(GamepadKeyMapper.isRingKey(KeyEvent.KEYCODE_BUTTON_THUMBR))
        assertTrue(GamepadKeyMapper.isRingKey(KeyEvent.KEYCODE_DPAD_CENTER))
        assertFalse(GamepadKeyMapper.isRingKey(KeyEvent.KEYCODE_BACK))
        assertFalse(GamepadKeyMapper.isRingKey(KeyEvent.KEYCODE_VOLUME_UP))
        assertNull(GamepadKeyMapper.map(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 0))
    }
}