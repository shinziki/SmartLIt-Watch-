package com.example.smartathlete.tracking

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Sit-ups with the hands behind the head (the form the pilot uses, 2026-11-30; arms crossed
 * on the chest passes too). The hands ride on the head, so the watch turns with the upper
 * body: one sit-up = the watch tilts out by a sit-up's worth and comes back.
 *
 * It follows the direction of gravity inside the watch (all three axes), so it doesn't matter
 * how the wrist sits behind the head. A rep is two halves (lying → up and up → lying, or the
 * other way round), each ending where the tilt turns back. A rep counts when:
 *  - each half turns at least [MIN_TURN_DEG]. Sitting up with the hands behind the head turns
 *    the head ~70-100°; a crunch, or pulling the head forward with the hands, ~30-45°
 *  - it comes back to where it started (within [MAX_RETURN_DEG])
 *  - at one end the forearm lies near level (lying back, elbows out)
 *  - the hands stay on the head: the wrist doesn't swing ([MAX_MOVE]) or flick ([MAX_SPIN]),
 *    and it turns about one axis rather than twirling ([MAX_TWIRL])
 *  - it turns about the same axis as the set's earlier reps (the body's left-right axis)
 *  - believable pace
 * Not ruled out from the wrist alone: standing and bowing with the hands on the head turns the
 * watch the same way.
 *
 * No Android classes: unit-tested with generated signals (SitUpConeSyntheticTest).
 */
class SitUpDetector {
    /** Each decision, for the log and diagnostics */
    var log: ((String) -> Unit)? = null

    var onRejected: (() -> Unit)? = null

    /** Turn (degrees) of the last counted rep, to compare rep sizes */
    var lastTurnDeg = 0f; private set

    private class Half(
        val from: FloatArray, val to: FloatArray, val deg: Float,
        val startAt: Long, val endAt: Long,
        val turnRad: Float, val spinPeak: Float, val movePeak: Float,
    )

    private var primed = false
    private var lastT = 0L
    private var hasGyro = false
    /** Gravity in the watch, lightly smoothed (m/s²) */
    private val grav = FloatArray(3)
    private val cur = FloatArray(3)
    /** Wrist acceleration besides gravity, lightly smoothed (m/s²) */
    private var moveSmooth = 0f

    // The half in progress: from the last turning point (anchor) to the furthest point so far
    private val anchor = FloatArray(3)
    private var anchorAt = 0L
    private val extreme = FloatArray(3)
    private var extremeDeg = 0f
    private var extremeAt = 0L
    private var turnSinceAnchor = 0f
    private var turnAtExtreme = 0f
    private var spinPeak = 0f
    private var movePeak = 0f
    /** When the furthest point last moved on (to tell a held end, e.g. lying after the last rep) */
    private var grewAt = 0L
    private var grewFromDeg = 0f

    /** First half of a rep, waiting for the way back */
    private var pending: Half? = null
    private var shortHalfAt = 0L
    /** The axis this set's reps turn about (watch coordinates), null = none yet */
    private var setAxis: FloatArray? = null
    private var lastRepAt = 0L

    fun reset() {
        primed = false
        shortHalfAt = 0L
        pending = null
        setAxis = null
        lastRepAt = 0L
        moveSmooth = 0f
    }

    /** One sample: time (ms), accelerometer (m/s²), gyroscope (rad/s). True when a sit-up counts. */
    fun onSample(t: Long, ax: Float, ay: Float, az: Float, gx: Float, gy: Float, gz: Float, gyro: Boolean): Boolean {
        hasGyro = gyro
        if (!primed) {
            grav[0] = ax; grav[1] = ay; grav[2] = az
            unit(grav, cur)
            startHalf(t, cur)
            lastT = t
            primed = true
            return false
        }
        val dt = ((t - lastT) / 1000f).coerceIn(0.001f, 0.2f)
        lastT = t
        val k = dt / (SMOOTH_S + dt)
        grav[0] += k * (ax - grav[0]); grav[1] += k * (ay - grav[1]); grav[2] += k * (az - grav[2])
        unit(grav, cur)
        val mag = sqrt(ax * ax + ay * ay + az * az)
        moveSmooth += (dt / (MOVE_SMOOTH_S + dt)) * (abs(mag - G) - moveSmooth)
        val spin = if (gyro) sqrt(gx * gx + gy * gy + gz * gz) else 0f
        turnSinceAnchor += spin * dt
        spinPeak = max(spinPeak, spin)
        movePeak = max(movePeak, moveSmooth)

        val deg = angleDeg(anchor, cur)
        if (deg > extremeDeg) {
            extremeDeg = deg
            copy(cur, extreme)
            extremeAt = t
            turnAtExtreme = turnSinceAnchor
            if (extremeDeg - grewFromDeg >= GROW_DEG) { grewAt = t; grewFromDeg = extremeDeg }
        }
        // Held still at the furthest point (lying back after the last rep, or a hold at the top)
        val held = extremeDeg - deg <= HOLD_DEG && t - grewAt >= HOLD_MS

        var counted = false
        if (extremeDeg >= HALF_MIN_DEG && (extremeDeg - deg >= TURN_BACK_DEG || held)) {
            // Turned back (or held there): a half ends at the furthest point
            counted = onHalf(Half(anchor.copyOf(), extreme.copyOf(), extremeDeg, anchorAt, extremeAt, turnAtExtreme, spinPeak, movePeak))
            // ...which starts the next half
            val turnAfter = turnSinceAnchor - turnAtExtreme
            copy(extreme, anchor)
            anchorAt = extremeAt
            turnSinceAnchor = turnAfter
            extremeDeg = angleDeg(anchor, cur)
            copy(cur, extreme)
            extremeAt = t
            turnAtExtreme = turnSinceAnchor
            spinPeak = spin
            movePeak = moveSmooth
            grewAt = t
            grewFromDeg = extremeDeg
        } else if (extremeDeg < HALF_MIN_DEG && t - anchorAt > HALF_MAX_MS) {
            // No real movement for a while (resting): start over from here
            startHalf(t, cur)
        }
        val p = pending
        if (p != null && t - p.startAt > REP_MAX_MS) pending = null
        return counted
    }

    private fun startHalf(t: Long, at: FloatArray) {
        copy(at, anchor)
        copy(at, extreme)
        anchorAt = t
        extremeAt = t
        extremeDeg = 0f
        turnSinceAnchor = 0f
        turnAtExtreme = 0f
        spinPeak = 0f
        movePeak = moveSmooth
        grewAt = t
        grewFromDeg = 0f
    }

    private fun onHalf(h: Half): Boolean {
        if (h.deg < MIN_TURN_DEG) {
            // A shallow out-and-back is one rejected attempt, not two.
            if (h.deg >= NOTE_DEG) {
                if (pending != null || (shortHalfAt > 0L && h.endAt - shortHalfAt <= REP_MAX_MS)) {
                    onRejected?.invoke()
                    shortHalfAt = 0L
                } else {
                    shortHalfAt = h.endAt
                }
            }
            if (h.deg >= NOTE_DEG) log?.invoke("Sit-up not counted: turned only ${"%.0f".format(h.deg)}° (didn't sit up / lie back)")
            pending = null
            return false
        }
        shortHalfAt = 0L
        val p = pending
        if (p == null) {
            pending = h
            return false
        }
        pending = null
        val why = judge(p, h)
        if (why != null) {
            onRejected?.invoke()
            log?.invoke("Sit-up not counted: $why")
            return false
        }
        lastTurnDeg = (p.deg + h.deg) / 2f
        lastRepAt = h.endAt
        log?.invoke("Sit-up ok: ${"%.0f".format(p.deg)}° / ${"%.0f".format(h.deg)}°, ${h.endAt - p.startAt} ms")
        return true
    }

    /** Why these two halves aren't a sit-up with the hands on the head, or null if they are. */
    private fun judge(p: Half, h: Half): String? {
        val dur = h.endAt - p.startAt
        val back = angleDeg(p.from, h.to)
        val level = min(abs(p.from[0]), abs(p.to[0]))
        val move = max(p.movePeak, h.movePeak)
        val spin = max(p.spinPeak, h.spinPeak)
        val turn = p.turnRad + h.turnRad
        val pitch = Math.toRadians((p.deg + h.deg).toDouble()).toFloat()
        val axis = cross(p.from, p.to).also { unitInPlace(it) }
        if (lastRepAt > 0L && p.startAt - lastRepAt > SET_GAP_MS) setAxis = null
        val known = setAxis
        val axisCos = if (known == null) 1f else abs(dot(axis, known))
        // The newest rep's axis is the reference from now on (a fake then can't lock out real reps)
        setAxis = axis
        return when {
            dur < MIN_REP_MS -> "too fast (${dur} ms)"
            min(p.endAt - p.startAt, h.endAt - h.startAt) < MIN_HALF_MS -> "jerk (${min(p.endAt - p.startAt, h.endAt - h.startAt)} ms)"
            dur > REP_MAX_MS -> "too slow (${dur} ms)"
            back > MAX_RETURN_DEG -> "didn't come back to where it started (${"%.0f".format(back)}° off)"
            level > LYING_MAX_FOREARM_G -> "forearm never level (${"%.2f".format(level)} g): not lying back with the hands behind the head"
            move > MAX_MOVE -> "wrist moved ${"%.1f".format(move)} m/s² (arm swung, hands not on the head)"
            hasGyro && spin > MAX_SPIN -> "wrist spun ${"%.1f".format(spin)} rad/s (flick, not a sit-up)"
            hasGyro && turn > MAX_TWIRL * pitch -> "wrist twirled (${"%.1f".format(turn)} rad turned for ${"%.1f".format(pitch)} rad of tilt)"
            axisCos < MIN_AXIS_COS -> "turned about another axis than the set's other reps (${"%.2f".format(axisCos)})"
            else -> null
        }
    }

    companion object {
        private const val G = 9.80665f
        /** Gravity smoothing (s): impacts out, the turn of a rep in */
        private const val SMOOTH_S = 0.09f
        private const val MOVE_SMOOTH_S = 0.05f
        /** A half needs at least this much turn before it can end */
        private const val HALF_MIN_DEG = 20f
        /** ...and ends once the tilt has come back this much from its furthest point */
        private const val TURN_BACK_DEG = 12f
        /** A half also ends when its furthest point hasn't moved on by [GROW_DEG] for [HOLD_MS]
         *  and the tilt stays within [HOLD_DEG] of it */
        private const val GROW_DEG = 2f
        private const val HOLD_MS = 500L
        private const val HOLD_DEG = 6f
        /** Halves smaller than a sit-up are only logged from this size up */
        private const val NOTE_DEG = 25f
        /** Smallest turn of a half that is a sit-up (see the class comment) */
        const val MIN_TURN_DEG = 50f
        /** Nothing moving this long: start over */
        private const val HALF_MAX_MS = 6_000L
        private const val MIN_REP_MS = 900L
        private const val MIN_HALF_MS = 300L
        /** Slowest rep, including a short hold at the top */
        private const val REP_MAX_MS = 10_000L
        /** Back where it started within this */
        private const val MAX_RETURN_DEG = 30f
        /** Lying back, the forearm lies within ~45° of level: gravity along it at most this (g) */
        private const val LYING_MAX_FOREARM_G = 0.7f
        /** Wrist acceleration besides gravity (m/s², ~0.6 g): the hands ride on the head */
        private const val MAX_MOVE = 6.0f
        /** Fastest believable turn (rad/s); a flick is faster */
        // An 80 degree rise in 0.6 s peaks near 3.7 rad/s, before sensor noise.
        private const val MAX_SPIN = 5.2f
        /** Rotation measured by the gyroscope at most this × the tilt (a twirl turns a lot for little tilt) */
        private const val MAX_TWIRL = 1.8f
        /** Same axis as the set's last rep: |cos| at least this (~45°) */
        private const val MIN_AXIS_COS = 0.7f
        /** A pause this long starts a new set (its axis is learnt again) */
        private const val SET_GAP_MS = 20_000L

        internal fun unit(v: FloatArray, out: FloatArray) {
            val n = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            if (n < 1e-6f) { out[0] = 0f; out[1] = 0f; out[2] = 1f; return }
            out[0] = v[0] / n; out[1] = v[1] / n; out[2] = v[2] / n
        }

        internal fun unitInPlace(v: FloatArray) = unit(v, v)

        internal fun copy(from: FloatArray, to: FloatArray) {
            to[0] = from[0]; to[1] = from[1]; to[2] = from[2]
        }

        internal fun dot(a: FloatArray, b: FloatArray): Float = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

        internal fun cross(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
            a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0],
        )

        /** Angle between two unit vectors, degrees */
        internal fun angleDeg(a: FloatArray, b: FloatArray): Float =
            Math.toDegrees(acos(dot(a, b).coerceIn(-1f, 1f).toDouble())).toFloat()
    }
}
