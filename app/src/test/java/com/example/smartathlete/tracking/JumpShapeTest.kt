package com.example.smartathlete.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JumpShape: the movement's phases come out where they should. */
class JumpShapeTest {
    private val g = 9.80665f

    /** Standing (1 g on z), a 1.5 g push, [airMs] weightless, a 3 g landing, standing. */
    private fun jumpBuffer(airMs: Long): Triple<MotionBuffer, Long, Long> {
        val buf = MotionBuffer(1000)
        var t = 0L
        fun hold(ms: Long, z: Float, spin: Float = 0f) { repeat((ms / 10).toInt()) { buf.add(t, 0f, 0f, z, 0f, 0f, spin); t += 10 } }
        hold(1500, g)
        hold(300, 1.5f * g, 2f)
        val takeoff = t
        hold(airMs, 0.05f * g, 1f)
        val impact = t
        hold(50, 3f * g)
        hold(500, g)
        return Triple(buf, takeoff, impact)
    }

    @Test
    fun phasesOfAJump() {
        val (buf, takeoff, impact) = jumpBuffer(400)
        val f = JumpShape.features(buf, takeoff, impact)
        assertNotNull(f)
        f!!
        assertEquals(JumpShape.SIZE, f.size)
        // Last pre-take-off slice: the push (~1.5 g, along gravity), wrist turning
        val lastPre = (JumpShape.PRE_BINS - 1) * 3
        assertEquals(1.5f, f[lastPre], 0.05f)
        assertEquals(1.5f, f[lastPre + 1], 0.05f)
        assertEquals(2f, f[lastPre + 2], 0.05f)
        // In the air: near weightless
        val air = JumpShape.PRE_BINS * 3
        for (b in 0 until JumpShape.AIR_BINS) assertTrue("air slice $b", f[air + b * 3] < 0.1f)
        // First slice after the landing holds the foot strike
        val post = (JumpShape.PRE_BINS + JumpShape.AIR_BINS) * 3
        assertTrue(f[post] > 1.5f)
        // Time in the air
        assertEquals(0.4f, f[JumpShape.SIZE - 1], 0.001f)
    }

    @Test
    fun noShapeWithoutEnoughMotionBeforeTheJump() {
        val buf = MotionBuffer(100)
        repeat(50) { buf.add(it * 10L, 0f, 0f, g, 0f, 0f, 0f) }
        assertNull(JumpShape.features(buf, 300L, 400L))
    }

    @Test
    fun modelGivesAProbability() {
        val d = JumpShape.SIZE
        val m = JumpShapeModel(FloatArray(d), FloatArray(d) { 1f }, FloatArray(d).also { it[d - 1] = 10f }, -4f, 0.5f)
        val (buf, takeoff, impact) = jumpBuffer(400)
        val p = m.pReal(JumpShape.features(buf, takeoff, impact)!!)
        // 10 * 0.4 s - 4 = 0 -> 0.5
        assertEquals(0.5f, p, 0.01f)
    }
}
