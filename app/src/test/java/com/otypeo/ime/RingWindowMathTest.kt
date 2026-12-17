package com.otypeo.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RingWindowMathTest {

    @Test
    fun windowOffsetsAreStrictlyIncreasingAroundTheDial() {
        val n = 30
        fun norm(v: Float) = ((v % 360f) + 360f) % 360f
        var prev = norm(RingMath.windowOffsetDeg(0, n))
        assertEquals(0f, prev, 0.001f)
        for (u in 1 until n) {
            val cur = norm(RingMath.windowOffsetDeg(u, n))
            assertTrue("offset[$u]=$cur must exceed $prev", cur > prev)
            prev = cur
        }
    }

    @Test
    fun spreadNearSelectionAndPackedDotsElsewhere() {
        assertEquals(21f, RingMath.windowOffsetDeg(1, 30), 0.001f)
        assertEquals(41f, RingMath.windowOffsetDeg(2, 30), 0.001f)
        assertEquals(-21f, RingMath.windowOffsetDeg(29, 30), 0.001f)
        assertEquals(-41f, RingMath.windowOffsetDeg(28, 30), 0.001f)

        // Hidden labels fill the remaining 264° with 25 evenly spaced slots (~10.56° apart),
        // leaving extra clearance past the ±2 bubble rims.
        val step = RingMath.windowOffsetDeg(4, 30) - RingMath.windowOffsetDeg(3, 30)
        assertTrue("dot step should be tighter than 12°: $step", step < 12f)
        assertTrue("first dot just past +41°", RingMath.windowOffsetDeg(3, 30) > 41f)
        assertTrue("last dot just before -41°", RingMath.windowOffsetDeg(27, 30) < 360f - 41f)
    }

    @Test
    fun bubbleHitTestRejectsPointsOffTheBubble() {
        // Circle centred at (100, 100) radius 40.
        assertTrue(RingMath.isOnBubble(100f, 100f, 100f, 100f, 40f))
        assertTrue(RingMath.isOnBubble(140f, 100f, 100f, 100f, 40f))
        assertTrue(RingMath.isOnBubble(100f, 60f, 100f, 100f, 40f))
        // Just outside the rim → not on the bubble.
        org.junit.Assert.assertFalse(RingMath.isOnBubble(140.5f, 100f, 100f, 100f, 40f))
        // Finger lifted inward/outward off the track → not on the bubble.
        org.junit.Assert.assertFalse(RingMath.isOnBubble(100f, 150f, 100f, 100f, 40f))
        org.junit.Assert.assertFalse(RingMath.isOnBubble(0f, 0f, 100f, 100f, 40f))
    }

    @Test
    fun visualAngleMapsBackToTheSameSlot() {
        val n = 30
        val step = 360f / n
        for (sel in intArrayOf(0, 1, 5, 12, 23, 29)) {
            val base = -90f + sel * step
            for (u in 0 until n) {
                val angle = base + RingMath.windowOffsetDeg(u, n)
                val got = RingMath.slotForVisualAngle(angle, n, sel, 0f)
                assertEquals("sel=$sel u=$u", (sel + u) % n, got)
            }
        }
    }
}