package com.example.smartathlete.tracking

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * PlayerLoad (AU) must not build up while the athlete stands still (user 2026-12-01: "AU still
 * counts despite the athlete didn't move and the heart rate is in baseline"). Summed sample by
 * sample, sensor noise alone added ~0.5-1 AU a minute.
 */
class PlayerLoadTest {
    private val g = 9.80665f

    /** 60 s at 100 Hz: gravity on z, sensor noise ([noise] m/s² per axis), plus [wave] (m/s² at 2 Hz). */
    private fun loadOf(noise: Float, wave: Float): Float {
        val rnd = Random(7)
        val f = File.createTempFile("load", ".csv")
        try {
            f.bufferedWriter().use { w ->
                w.write("# profile=jump\n# drill=Jump squats\n# gyro=true\n# barometer=false\n# hrSensor=true\n")
                w.write("H,1000,72\n")
                for (i in 0 until 6000) {
                    val t = 1000L + i * 10
                    val n = { (rnd.nextFloat() - 0.5f) * 2f * noise }
                    val z = g + wave * sin(2 * PI * 2.0 * i / 100.0).toFloat() + n()
                    w.write("S,$t,${n()},${n()},$z,0,0,0,1\n")
                    if (i % 100 == 0) w.write("H,$t,72\n")
                }
            }
            var load = 0f
            ReplayHarness.replay(f) { load = it.playerLoad }
            return load
        } finally {
            f.delete()
        }
    }

    @Test
    fun noLoadWhileStandingStill() {
        // Noise of a Galaxy Watch 5 at rest (~0.005-0.01 g per axis)
        val load = loadOf(noise = 0.08f, wave = 0f)
        assertTrue("still for a minute added $load AU", load < 0.05f)
    }

    @Test
    fun movementStillAddsLoad() {
        val load = loadOf(noise = 0.08f, wave = 3f)
        assertTrue("a minute of movement added only $load AU", load > 1f)
    }
}
