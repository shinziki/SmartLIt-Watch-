package com.example.smartathlete.tracking

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Zig-zag shuffle: one rep = one cone. The athlete faces forward and shuffles sideways
 * (diagonally) to a cone, then changes direction to the next one (pilot 2026-11-30).
 *
 * The watch works out the sideways direction (the horizontal direction the wrist accelerates
 * most along, learnt over the last seconds) and follows the sideways speed. Each cone shows as
 * a change of direction: braking at the cone, then pushing off the other way. A shuffle leg to
 * a cone counts when:
 *  - it lasts long enough and goes fast and far enough sideways ([LEG_MIN_MS], [V_PEAK],
 *    [DISP_MIN]): wobbling or shuffling on the spot doesn't
 *  - the feet move: at least [MIN_STEPS] foot strikes (up-down jolts) in the leg. Moving only
 *    the arm side to side has none
 *  - the wrist stays steady: in a shuffle the arms are held in front and travel with the body,
 *    while waving an arm turns the wrist ([MAX_MEAN_SPIN], [MAX_TILT_DEG])
 * The last cone of a set counts too: braking there is the change of direction.
 *
 * No Android classes: unit-tested with generated signals (SitUpConeSyntheticTest).
 */
class ConeShuffleDetector {
    /** Each decision, for the log and diagnostics */
    var log: ((String) -> Unit)? = null

    private var primed = false
    private var lastT = 0L
    private var hasGyro = false

    /** Gravity in the watch (m/s²): carried by the gyroscope, pulled slowly to the accelerometer */
    private val grav = FloatArray(3)
    private val up = FloatArray(3)
    /** Horizontal acceleration covariance (xx, yy, zz, xy, xz, yz), for the sideways direction */
    private val cov = FloatArray(6)
    /** Sideways direction in the watch (unit, horizontal) */
    private val side = FloatArray(3)
    /** Sideways speed (m/s), leaky so drift fades */
    private var v = 0f

    // The leg in progress
    private var legSign = 0
    private var legStartAt = 0L
    private var legPeakV = 0f
    private var legDisp = 0f
    private var legSteps = 0
    private var legTurn = 0f
    private val legStartUp = FloatArray(3)

    private var aboveStep = false
    private var lastStepAt = 0L

    fun reset() {
        primed = false
        v = 0f
        legSign = 0
        cov.fill(0f)
    }

    /** One sample: time (ms), accelerometer (m/s²), gyroscope (rad/s). True when a cone counts. */
    fun onSample(t: Long, ax: Float, ay: Float, az: Float, gx: Float, gy: Float, gz: Float, gyro: Boolean): Boolean {
        hasGyro = gyro
        if (!primed) {
            grav[0] = ax; grav[1] = ay; grav[2] = az
            SitUpDetector.unit(grav, up)
            // Any horizontal direction to start with; the real one is learnt
            val seed = if (abs(up[0]) < 0.9f) floatArrayOf(1f, 0f, 0f) else floatArrayOf(0f, 1f, 0f)
            horizontal(seed)
            SitUpDetector.copy(seed, side)
            lastT = t
            primed = true
            return false
        }
        val dt = ((t - lastT) / 1000f).coerceIn(0.001f, 0.2f)
        lastT = t

        // Gravity: turned with the wrist (a fixed direction seen from a turning watch changes
        // by -ω × g), then nudged toward the accelerometer
        if (gyro) {
            val cx = gy * grav[2] - gz * grav[1]
            val cy = gz * grav[0] - gx * grav[2]
            val cz = gx * grav[1] - gy * grav[0]
            grav[0] -= cx * dt; grav[1] -= cy * dt; grav[2] -= cz * dt
        }
        val k = dt / ((if (gyro) GRAV_TAU_GYRO_S else GRAV_TAU_S) + dt)
        grav[0] += k * (ax - grav[0]); grav[1] += k * (ay - grav[1]); grav[2] += k * (az - grav[2])
        SitUpDetector.unit(grav, up)

        // Acceleration of the wrist itself, split into up-down and horizontal
        val lx = ax - grav[0]; val ly = ay - grav[1]; val lz = az - grav[2]
        val vert = lx * up[0] + ly * up[1] + lz * up[2]
        val hx = lx - vert * up[0]; val hy = ly - vert * up[1]; val hz = lz - vert * up[2]

        // Foot strikes: a jolt upward
        if (vert > STEP_ACC && !aboveStep && t - lastStepAt > STEP_GAP_MS) {
            lastStepAt = t
            legSteps += 1
        }
        aboveStep = vert > STEP_ACC

        // Sideways direction: where the horizontal acceleration is biggest lately
        val kc = dt / (AXIS_TAU_S + dt)
        cov[0] += kc * (hx * hx - cov[0]); cov[1] += kc * (hy * hy - cov[1]); cov[2] += kc * (hz * hz - cov[2])
        cov[3] += kc * (hx * hy - cov[3]); cov[4] += kc * (hx * hz - cov[4]); cov[5] += kc * (hy * hz - cov[5])
        val n = floatArrayOf(
            cov[0] * side[0] + cov[3] * side[1] + cov[4] * side[2],
            cov[3] * side[0] + cov[1] * side[1] + cov[5] * side[2],
            cov[4] * side[0] + cov[5] * side[1] + cov[2] * side[2],
        )
        if (horizontal(n)) {
            if (SitUpDetector.dot(n, side) < 0f) { n[0] = -n[0]; n[1] = -n[1]; n[2] = -n[2] }
            SitUpDetector.copy(n, side)
        } else {
            horizontal(side)
        }

        val aSide = hx * side[0] + hy * side[1] + hz * side[2]
        v = (v + aSide * dt) * (1f - dt / VEL_TAU_S)

        val spin = if (gyro) sqrt(gx * gx + gy * gy + gz * gz) else 0f
        if (legSign != 0) {
            legTurn += spin * dt
            legPeakV = max(legPeakV, v * legSign)
            legDisp += abs(v) * dt
        }

        var counted = false
        when {
            legSign == 0 -> if (abs(v) > V_ON) startLeg(if (v > 0f) 1 else -1, t)
            v * legSign < -V_ON -> {
                // Changed direction: the leg reached its cone
                counted = judgeLeg(t)
                startLeg(-legSign, t)
            }
            t - legStartAt > LEG_MAX_MS -> legSign = 0   // no change of direction: not a cone drill
        }
        return counted
    }

    private fun startLeg(sign: Int, t: Long) {
        legSign = sign
        legStartAt = t
        legPeakV = 0f
        legDisp = 0f
        legSteps = 0
        legTurn = 0f
        SitUpDetector.copy(up, legStartUp)
    }

    private fun judgeLeg(t: Long): Boolean {
        val dur = t - legStartAt
        val meanSpin = legTurn / max(0.001f, dur / 1000f)
        val tilt = SitUpDetector.angleDeg(legStartUp, up)
        val why = when {
            dur < LEG_MIN_MS -> "changed direction after only $dur ms (not a shuffle to a cone)"
            legPeakV < V_PEAK -> "too slow sideways (${"%.2f".format(legPeakV)} m/s)"
            legDisp < DISP_MIN -> "moved only ~${"%.1f".format(legDisp)} m sideways"
            legSteps < MIN_STEPS -> "feet didn't move ($legSteps foot strikes): only the arm moved"
            hasGyro && meanSpin > MAX_MEAN_SPIN -> "wrist swung (${"%.1f".format(meanSpin)} rad/s on average): arm waved"
            tilt > MAX_TILT_DEG -> "wrist turned ${"%.0f".format(tilt)}° (arm waved, not carried)"
            else -> null
        }
        if (why != null) {
            log?.invoke("Cone not counted: $why")
            return false
        }
        log?.invoke("Cone ok: $dur ms, ${"%.2f".format(legPeakV)} m/s, ~${"%.1f".format(legDisp)} m, $legSteps foot strikes")
        return true
    }

    /** Removes the up-down part of [vec] and makes it unit length; false if nothing is left. */
    private fun horizontal(vec: FloatArray): Boolean {
        val d = SitUpDetector.dot(vec, up)
        vec[0] -= d * up[0]; vec[1] -= d * up[1]; vec[2] -= d * up[2]
        val len = sqrt(SitUpDetector.dot(vec, vec))
        if (len < 1e-6f) return false
        vec[0] /= len; vec[1] /= len; vec[2] /= len
        return true
    }

    companion object {
        /** Drills counted in cones: zig-zag shuffles ("Zig-zag shuffle"), not zig-zag hops */
        fun appliesTo(name: String?): Boolean {
            val n = name?.lowercase()?.replace('-', ' ') ?: return false
            return ("zig zag" in n || "zigzag" in n) && "shuffle" in n
        }

        private const val GRAV_TAU_GYRO_S = 2.0f
        private const val GRAV_TAU_S = 0.6f
        /** Foot strike: the wrist jolts upward at least this (m/s², ~0.25 g) */
        private const val STEP_ACC = 2.5f
        private const val STEP_GAP_MS = 150L
        /** The sideways direction is learnt over about this long */
        private const val AXIS_TAU_S = 4f
        /** Speed leaks away over this (keeps drift out of a long run) */
        private const val VEL_TAU_S = 1.2f
        /** Sideways speed that starts / reverses a leg (m/s) */
        private const val V_ON = 0.3f
        // A leg to a cone (see the class comment)
        private const val LEG_MIN_MS = 450L
        private const val LEG_MAX_MS = 6_000L
        private const val V_PEAK = 0.6f
        private const val DISP_MIN = 0.35f
        private const val MIN_STEPS = 2
        private const val MAX_MEAN_SPIN = 2.5f
        private const val MAX_TILT_DEG = 45f
    }
}
