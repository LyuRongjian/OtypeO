package com.otypeo.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RingMathTest {

    @Test
    fun angleMapsToClockwiseSlotsStartingAtTop() {
        val n = 30
        assertEquals(0, RingMath.slotForAngle(-90f, n, 0, 0.13f))
        assertEquals(7, RingMath.slotForAngle(0f, n, 0, 0.13f))      // right -> slot 7 (h)
        assertEquals(15, RingMath.slotForAngle(90f, n, 0, 0.13f))     // down
        assertEquals(22, RingMath.slotForAngle(180f, n, 0, 0.13f))    // left
        assertEquals(0, RingMath.slotForAngle(270f, n, 0, 0.13f))     // up again
    }

    @Test
    fun hysteresisKeepsCurrentSlotNearBoundary() {
        val n = 30 // step = 12 degrees, margin = 12 * 0.13 = 1.56
        // rel angle 7 is just past the 6-degree boundary but inside the margin
        assertEquals(0, RingMath.slotForAngle(-90f + 7f, n, 0, 0.13f))
        // rel angle 9 is clearly past the boundary + margin -> next slot
        assertEquals(1, RingMath.slotForAngle(-90f + 9f, n, 0, 0.13f))
        // going counter-clockwise from slot 0
        assertEquals(29, RingMath.slotForAngle(-90f - 9f, n, 0, 0.13f))
    }

    @Test
    fun negativeAnglesWrapAround() {
        assertEquals(7, RingMath.slotForAngle(-360f, 30, 0, 0.13f))
    }
}

class ChineseEngineTest {

    // Lines are ordered by descending frequency, exactly like the real asset.
    private val engine = ChineseEngine.fromLines(
        listOf(
            "he\t600\t和",
            "hao\t500\t好",
            "hai\t450\t还",
            "hao\t400\t号",
            "ha\t350\t哈",
            "hao\t300\t毫",
            "hen\t300\t很",
            "hao\t250\t好吃", // not a real pinyin, but valid for prefix ordering checks
            "huo\t200\t和",
        ),
    )

    @Test
    fun exactPinyinMatchesComeBeforePrefixMatches() {
        assertEquals(listOf("好", "号", "毫"), engine.query("hao", 3))
    }

    @Test
    fun partialPinyinMatchesByPrefixInFrequencyOrder() {
        // exact "ha" first (哈), then prefix matches by frequency: 好 (hao), 还 (hai)
        assertEquals(listOf("哈", "好", "还"), engine.query("ha", 3))
    }

    @Test
    fun duplicateWordsAreRemoved() {
        assertEquals(listOf("和", "好", "还", "号", "哈"), engine.query("h", 5))
        assertEquals(1, engine.query("h", 50).count { it == "和" })
    }

    @Test
    fun emptyPrefixOrUnknownPrefixReturnsEmpty() {
        assertTrue(engine.query("", 12).isEmpty())
        assertTrue(engine.query("zzz", 12).isEmpty())
    }
}

class RingControllerTest {

    private fun controllerWithEngine(chinese: Boolean = true): RingController {
        val engine = ChineseEngine.fromLines(
            listOf(
                "hao\t500\t好",
                "he\t400\t和",
                "hen\t300\t很",
                "hong\t200\t红",
                "ha\t100\t哈",
            ),
        )
        return RingController(chinese = chinese, sensitivity = 2, vibrate = true).apply {
            setEngine(engine)
        }
    }

    private fun RingController.selectLetter(letter: Char) {
        selectOuter(letter - 'a')
    }

    @Test
    fun englishModeCommitsLettersDirectly() {
        val c = controllerWithEngine(chinese = false)
        assertEquals(listOf(Command.Commit("a")), c.pressOuter())
        c.rotateOuter(1)
        assertEquals(listOf(Command.Commit("b")), c.pressOuter())
        assertFalse(c.innerVisible)
        assertTrue(c.composing.isEmpty())
    }

    @Test
    fun shiftProducesOneUppercaseLetter() {
        val c = controllerWithEngine(chinese = false)
        c.selectOuter(27) // Aa
        assertTrue(c.pressOuter().isEmpty())
        assertTrue(c.shift)
        assertEquals("A", c.items[0].label)
        c.selectOuter(0)
        assertEquals(listOf(Command.Commit("A")), c.pressOuter())
        assertFalse(c.shift)
        assertEquals("a", c.items[0].label)
    }

    @Test
    fun chineseModeShowsInnerCandidateRingAndRightStickCommits() {
        val c = controllerWithEngine()
        c.selectLetter('h')
        assertTrue(c.pressOuter().isEmpty())
        assertEquals("h", c.composing)
        assertEquals(listOf("好", "和", "很", "红", "哈"), c.candidates)
        assertTrue(c.innerVisible)

        assertTrue(c.rotateInner(1))
        assertEquals(1, c.innerIndex)
        assertEquals(listOf(Command.Commit("和")), c.pressInner())
        assertTrue(c.composing.isEmpty())
        assertFalse(c.innerVisible)
    }

    @Test
    fun innerIndexWrapsAround() {
        val c = controllerWithEngine()
        c.selectLetter('h')
        c.pressOuter()
        c.rotateInner(-1)
        assertEquals(c.candidates.lastIndex, c.innerIndex)
    }

    @Test
    fun pointingSticksSelectSlots() {
        val c = controllerWithEngine()
        // Left stick aimed at the visual position of slot 7 ('h') on the spread dial.
        val hAngle = -90f + RingMath.windowOffsetDeg(7, 30)
        assertTrue(c.pointOuter(hAngle))
        assertEquals(7, c.outerIndex)
        c.pressOuter()
        assertEquals("h", c.composing)

        // Right stick right -> slot 1 of 5 candidates (index 1, 和)
        assertTrue(c.pointInner(0f))
        assertEquals(1, c.innerIndex)
        assertEquals(listOf(Command.Commit("和")), c.pressInner())
    }

    @Test
    fun addingMoreLettersRefreshesCandidates() {
        val c = controllerWithEngine()
        c.selectLetter('h')
        c.pressOuter()
        assertEquals(5, c.candidates.size)
        c.selectLetter('a')
        c.pressOuter()
        assertEquals("ha", c.composing)
        // exact "ha" (哈) first, then prefix "hao..." (好)
        assertEquals(listOf("哈", "好"), c.candidates)
        assertEquals(0, c.innerIndex)
    }

    @Test
    fun backspaceEditsPinyinBufferBeforeText() {
        val c = controllerWithEngine()
        c.selectLetter('h')
        c.pressOuter()
        c.selectLetter('a')
        c.pressOuter()
        assertTrue(c.backspace().isEmpty())
        assertEquals("h", c.composing)
        assertTrue(c.backspace().isEmpty())
        assertEquals("", c.composing)
        assertEquals(listOf(Command.DeleteBackward), c.backspace())
    }

    @Test
    fun functionKeyCommitsTopCandidateThenSwitchesPage() {
        val c = controllerWithEngine()
        c.selectLetter('h')
        c.pressOuter()
        c.selectOuter(28) // 123
        val commands = c.pressOuter()
        assertEquals(listOf(Command.Commit("好")), commands)
        assertEquals(Page.DIGITS, c.page)
        assertEquals("", c.composing)
        assertEquals(RingAction.COMMIT_TEXT, c.items[0].action)
        assertEquals(listOf(Command.Commit("1")), c.pressOuter())
    }

    @Test
    fun digitsAndSymbolsPagesCanReturnToLetters() {
        val c = controllerWithEngine()
        c.selectOuter(28)
        c.pressOuter()
        assertEquals(Page.DIGITS, c.page)
        val abcIndex = c.items.indexOfFirst { it.action == RingAction.BACK_TO_LETTERS }
        c.selectOuter(abcIndex)
        assertTrue(c.pressOuter().isEmpty())
        assertEquals(Page.LETTERS, c.page)

        c.selectOuter(26) // !#
        c.pressOuter()
        assertEquals(Page.SYMBOLS, c.page)
        assertEquals(RingAction.COMMIT_TEXT, c.items[0].action)
        c.selectOuter(c.items.indexOfFirst { it.action == RingAction.BACK_TO_LETTERS })
        c.pressOuter()
        assertEquals(Page.LETTERS, c.page)
    }

    @Test
    fun symbolsAndDigitsArePagedIntoReadableBubbleGroups() {
        val c = controllerWithEngine()
        c.selectOuter(26) // !#
        c.pressOuter()
        assertEquals(Page.SYMBOLS, c.page)
        assertEquals(14, c.items.size)
        val next = c.items.indexOfFirst { it.action == RingAction.NEXT_SYMBOLS }
        assertTrue(next >= 0)
        c.selectOuter(next)
        c.pressOuter()
        assertEquals(1, c.symbolPage)
        assertEquals(14, c.items.size)
        c.selectOuter(c.items.indexOfFirst { it.action == RingAction.NEXT_SYMBOLS })
        c.pressOuter()
        assertEquals(2, c.symbolPage)
        assertEquals(13, c.items.size)
        c.selectOuter(c.items.indexOfFirst { it.action == RingAction.NEXT_SYMBOLS })
        c.pressOuter()
        assertEquals(0, c.symbolPage)

        c.selectOuter(c.items.indexOfFirst { it.action == RingAction.BACK_TO_LETTERS })
        c.pressOuter()
        c.selectOuter(28) // 123
        c.pressOuter()
        assertEquals(Page.DIGITS, c.page)
        assertEquals(15, c.items.size)
        c.selectOuter(c.items.indexOfFirst { it.action == RingAction.NEXT_DIGITS })
        c.pressOuter()
        assertEquals(1, c.digitPage)
        assertEquals(14, c.items.size)
        c.selectOuter(c.items.indexOfFirst { it.action == RingAction.NEXT_DIGITS })
        c.pressOuter()
        assertEquals(0, c.digitPage)
    }

    @Test
    fun menuTogglesSettingsAndHides() {
        val c = controllerWithEngine()
        c.selectOuter(29) // gear
        c.pressOuter()
        assertEquals(Page.MENU, c.page)
        assertEquals(9, c.items.size)

        c.selectOuter(0)
        c.pressOuter()
        assertFalse(c.chineseEnabled)

        c.selectOuter(2) // sensitivity +
        c.pressOuter()
        assertEquals(3, c.sensitivity)
        c.selectOuter(1) // sensitivity -
        c.pressOuter()
        c.pressOuter()
        assertEquals(1, c.sensitivity)

        c.selectOuter(3) // preview dimmer
        c.pressOuter()
        assertTrue(c.previewOpacity < RingController.DEFAULT_PREVIEW_OPACITY)
        val dimmed = c.previewOpacity
        c.selectOuter(4) // preview brighter
        c.pressOuter()
        c.pressOuter()
        c.pressOuter()
        c.pressOuter()
        c.pressOuter()
        c.pressOuter()
        c.pressOuter() // clamps at max 0.90
        assertEquals(RingController.MAX_PREVIEW_OPACITY, c.previewOpacity, 0.001f)
        assertTrue(dimmed < c.previewOpacity)

        c.selectOuter(5) // vibrate toggle
        c.pressOuter()
        assertFalse(c.vibrateEnabled)

        c.selectOuter(6) // large text toggle
        assertFalse(c.largeText)
        c.pressOuter()
        assertTrue(c.largeText)

        c.selectOuter(7) // hide
        assertEquals(listOf(Command.Hide), c.pressOuter())

        c.selectOuter(8) // back
        c.pressOuter()
        assertEquals(Page.LETTERS, c.page)
    }

    @Test
    fun englishModeDoesNotCreateCandidates() {
        val c = controllerWithEngine(chinese = false)
        c.selectLetter('h')
        assertEquals(listOf(Command.Commit("h")), c.pressOuter())
        assertFalse(c.innerVisible)
    }

    @Test
    fun unknownPinyinKeepsBufferWithoutCandidates() {
        val c = controllerWithEngine()
        c.selectLetter('v'); c.pressOuter()
        c.selectLetter('v'); c.pressOuter()
        assertEquals("vv", c.composing)
        assertTrue(c.candidates.isEmpty())
        assertFalse(c.innerVisible)
        assertTrue(c.isComposing)
        assertTrue(c.pressInner().isEmpty())
    }

    private fun pagedController(total: Int = 30): RingController {
        val lines = (0 until total).map { "na\t${1000 - it}\t词$it" }
        val engine = ChineseEngine.fromLines(lines)
        return RingController(chinese = true, sensitivity = 2, vibrate = true).apply {
            setEngine(engine)
            selectLetter('n'); pressOuter()
            selectLetter('a'); pressOuter()
        }
    }

    @Test
    fun manyCandidatesAreSplitIntoInnerPages() {
        val c = pagedController(30)
        assertEquals("na", c.composing)
        assertEquals(30, c.totalCandidates)
        assertEquals(3, c.innerPageCount)
        assertEquals(0, c.innerPage)
        assertEquals((0 until 12).map { "词$it" }, c.candidates)
        assertTrue(c.innerVisible)

        // L1/R1-style jump to next page shows candidates 12..23.
        assertTrue(c.pageInner(1))
        assertEquals(1, c.innerPage)
        assertEquals(0, c.innerIndex)
        assertEquals((12 until 24).map { "词$it" }, c.candidates)

        // Selecting and confirming works on the current page.
        assertTrue(c.rotateInner(2))
        assertEquals(listOf(Command.Commit("词14")), c.pressInner())

        // Last page holds the remainder (24..29) and prev page wraps around.
        val c2 = pagedController(30)
        assertTrue(c2.pageInner(-1))
        assertEquals(2, c2.innerPage)
        assertEquals((24 until 30).map { "词$it" }, c2.candidates)
        assertTrue(c2.pageInner(1))
        assertEquals(0, c2.innerPage)
    }

    @Test
    fun rotatingPastPageEdgeRollsOverToNeighbouringPage() {
        val c = pagedController(30)
        c.selectInner(11) // last slot on page 0
        assertTrue(c.rotateInner(1))
        assertEquals(1, c.innerPage)
        assertEquals(0, c.innerIndex)
        assertEquals("词12", c.candidates[c.innerIndex])

        assertTrue(c.rotateInner(-1))
        assertEquals(0, c.innerPage)
        assertEquals(11, c.innerIndex)
        assertEquals("词11", c.candidates[c.innerIndex])

        // Editing the pinyin buffer resets back to the first page.
        c.backspace()
        assertEquals(0, c.innerPage)
        assertEquals(0, c.innerIndex)
    }

    @Test
    fun pageControlsAreInertWithSinglePageOrNoCandidates() {
        val c = controllerWithEngine()
        c.selectLetter('h'); c.pressOuter()
        assertEquals(1, c.innerPageCount)
        assertFalse(c.pageInner(1))
        assertEquals(0, c.innerPage)
    }
}