package com.example.smartathlete.tracking

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * The shape of a whole jump-like movement, for telling a real jump from a movement whose
 * summary numbers look the same (pilot 2026-12-02: standing up out of a tuck jump's landing
 * with an arm swing counted as more tuck jumps; no threshold on flight time, weightless time,
 * landing or timing separated them from real tucks).
 *
 * The movement is cut into phases around the detector's take-off and landing:
 *   before   [PRE_MS] before take-off (the dip and the arm drive), [PRE_BINS] slices
 *   in air   take-off to landing, [AIR_BINS] slices (stretched to fit any flight)
 *   after    [POST_MS] after landing (the foot strike and absorption), [POST_BINS] slices
 * and each slice gives three numbers: acceleration strength (g), acceleration along gravity
 * (g, gravity from the standing still before the dip) and wrist rotation speed (rad/s).
 * Plus the time in the air (s). The same code runs on the watch and in the trainer
 * (test JumpShapeTrainer), so the model sees exactly what the watch computes.
 */
object JumpShape {
    const val PRE_MS = 600L
    const val PRE_BINS = 6
    const val AIR_BINS = 6
    const val POST_MS = 200L
    const val POST_BINS = 2
    /** Gravity direction: the average reading over this stretch before take-off */
    private const val GRAVITY_FROM_MS = 1_000L
    private const val GRAVITY_TO_MS = 600L
    private const val G = 9.80665f
    const val SIZE = (PRE_BINS + AIR_BINS + POST_BINS) * 3 + 1

    /** Feature vector, or null when the buffer doesn't cover the movement. */
    fun features(buf: MotionBuffer, takeoffAt: Long, impactAt: Long): FloatArray? {
        if (impactAt <= takeoffAt) return null
        val from = takeoffAt - GRAVITY_FROM_MS
        if (buf.oldest() > takeoffAt - PRE_MS || buf.newest() < impactAt) return null

        // Gravity direction from standing before the dip (falls back to the whole pre-window)
        var gx = 0f; var gy = 0f; var gz = 0f; var n = 0
        buf.forEach(from, takeoffAt - GRAVITY_TO_MS) { _, ax, ay, az, _, _, _ -> gx += ax; gy += ay; gz += az; n++ }
        if (n == 0) buf.forEach(takeoffAt - PRE_MS, takeoffAt) { _, ax, ay, az, _, _, _ -> gx += ax; gy += ay; gz += az; n++ }
        val gn = sqrt(gx * gx + gy * gy + gz * gz)
        if (gn < 1e-3f) return null
        gx /= gn; gy /= gn; gz /= gn

        val out = FloatArray(SIZE)
        var k = 0
        fun phase(start: Long, end: Long, bins: Int) {
            val width = (end - start).toFloat() / bins
            for (b in 0 until bins) {
                val s = start + (b * width).toLong()
                val e = start + ((b + 1) * width).toLong()
                var mag = 0f; var vert = 0f; var rot = 0f; var c = 0
                buf.forEach(s, e) { _, ax, ay, az, wx, wy, wz ->
                    mag += sqrt(ax * ax + ay * ay + az * az)
                    vert += ax * gx + ay * gy + az * gz
                    rot += sqrt(wx * wx + wy * wy + wz * wz)
                    c++
                }
                // An empty slice (a very short flight) reads as standing still
                out[k++] = if (c > 0) mag / c / G else 1f
                out[k++] = if (c > 0) vert / c / G else 1f
                out[k++] = if (c > 0) rot / c else 0f
            }
        }
        phase(takeoffAt - PRE_MS, takeoffAt, PRE_BINS)
        phase(takeoffAt, impactAt, AIR_BINS)
        phase(impactAt, impactAt + POST_MS, POST_BINS)
        out[k] = (impactAt - takeoffAt) / 1000f
        return out
    }
}

/**
 * A trained jump-shape model: logistic regression on standardized [JumpShape] features.
 * [pReal] is the probability the movement was a real jump.
 */
class JumpShapeModel(
    private val mean: FloatArray,
    private val std: FloatArray,
    private val weights: FloatArray,
    private val bias: Float,
    /** Below this a movement isn't counted */
    val threshold: Float,
) {
    fun pReal(f: FloatArray): Float {
        var z = bias
        for (i in weights.indices) z += weights[i] * (f[i] - mean[i]) / std[i]
        return 1f / (1f + exp(-z))
    }
}

/** The last few seconds of raw motion, for [JumpShape]. Times are sensor ms. */
class MotionBuffer(private val capacity: Int = 400) {
    private val t = LongArray(capacity)
    private val v = Array(6) { FloatArray(capacity) }
    private var head = 0
    private var count = 0

    fun add(time: Long, ax: Float, ay: Float, az: Float, gx: Float, gy: Float, gz: Float) {
        t[head] = time
        v[0][head] = ax; v[1][head] = ay; v[2][head] = az
        v[3][head] = gx; v[4][head] = gy; v[5][head] = gz
        head = (head + 1) % capacity
        if (count < capacity) count++
    }

    fun clear() { head = 0; count = 0 }

    fun oldest(): Long = if (count == 0) Long.MAX_VALUE else t[(head - count + capacity) % capacity]
    fun newest(): Long = if (count == 0) Long.MIN_VALUE else t[(head - 1 + capacity) % capacity]

    /** Calls [f] for every sample with from <= time < to, oldest first. */
    inline fun forEach(from: Long, to: Long, f: (Long, Float, Float, Float, Float, Float, Float) -> Unit) {
        for (k in 0 until size()) {
            val i = index(k)
            val time = timeAt(i)
            if (time < from) continue
            if (time >= to) break
            f(time, valueAt(0, i), valueAt(1, i), valueAt(2, i), valueAt(3, i), valueAt(4, i), valueAt(5, i))
        }
    }

    fun size(): Int = count
    fun index(k: Int): Int = (head - count + k + capacity) % capacity
    fun timeAt(i: Int): Long = t[i]
    fun valueAt(axis: Int, i: Int): Float = v[axis][i]
}
