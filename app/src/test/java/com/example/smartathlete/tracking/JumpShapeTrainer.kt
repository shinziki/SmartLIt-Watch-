package com.example.smartathlete.tracking

import org.junit.Test
import java.io.File
import java.util.Locale
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Jump-shape labelling and training (see JumpShape, TuckShapeModel).
 *
 *  exportCandidates  every jump-like movement the watch judged in each recording, as
 *                    build/candidates/<recording>.csv (seconds from the recording's first
 *                    sample, drill, air time, verdict): the list to label against a video.
 *  trainTuckModel    trains on the tuck-jump rows of Watch/diagnostics/jump_labels.csv,
 *                    tests on each recording held out in turn, and writes
 *                    build/generated-model/TuckShapeModel.kt plus a report. Copy the model
 *                    over src/main/.../TuckShapeModel.kt once the held-out results are good.
 *
 * jump_labels.csv: file,takeoff_s,label,drill,note — label "real" or "not"; takeoff_s as in
 * the candidates export (matched to the nearest judged take-off within [MATCH_MS]).
 */
class JumpShapeTrainer {
    private val dir = File("../diagnostics")

    private data class Candidate(val takeoff: Long, val impact: Long, val drill: String, val verdict: String)

    private class Recording(val file: File, val firstSample: Long, val buffer: MotionBuffer, val candidates: List<Candidate>)

    private fun load(file: File): Recording {
        var n = 0
        file.forEachLine { if (it.startsWith("S,")) n++ }
        val buf = MotionBuffer(maxOf(1, n))
        var first = 0L
        // Drill by time, from the drill events
        val drillAt = mutableListOf<Pair<Long, String>>()
        file.forEachLine { l ->
            if (l.startsWith("S,")) {
                val p = l.split(',')
                val t = p[1].toLong()
                if (first == 0L) first = t
                buf.add(t, p[2].toFloat(), p[3].toFloat(), p[4].toFloat(), p[5].toFloat(), p[6].toFloat(), p[7].toFloat())
            } else if (l.startsWith("E,")) {
                val p = l.split(',', limit = 4)
                if (p[2] == "drill") {
                    val name = p.getOrNull(3)?.substringAfter('\'', "")?.substringBeforeLast('\'') ?: ""
                    drillAt += p[1].toLong() to name
                }
            }
        }
        val header = file.useLines { lines -> lines.takeWhile { it.startsWith("#") }.toList() }
        val firstDrill = header.firstOrNull { it.startsWith("# drill=") }?.substringAfter("=") ?: ""
        fun drillAt(t: Long) = drillAt.lastOrNull { it.first <= t }?.second ?: firstDrill

        val rx = Regex("""t0=(\d+) at=(\d+).*-> (JUMP|no)""")
        val cands = mutableListOf<Candidate>()
        for (s in ReplayHarness.replay(file).segments) for ((kind, msg) in s.notes) {
            if (kind != "jump_judge") continue
            val m = rx.find(msg) ?: continue
            val t0 = m.groupValues[1].toLong()
            cands += Candidate(t0, m.groupValues[2].toLong(), drillAt(t0), m.groupValues[3])
        }
        return Recording(file, first, buf, cands)
    }

    @Test
    fun exportCandidates() {
        val files = dir.listFiles { f -> f.name.endsWith("_plyo.csv") || f.name.endsWith("_jump.csv") }?.sortedBy { it.name }.orEmpty()
        val out = File("build/candidates").apply { mkdirs() }
        for (f in files) {
            val r = load(f)
            val sb = StringBuilder("takeoff_s,drill,air_ms,verdict\n")
            for (c in r.candidates) {
                sb.append(String.format(Locale.US, "%.2f,%s,%d,%s\n", (c.takeoff - r.firstSample) / 1000.0, c.drill, c.impact - c.takeoff, c.verdict))
            }
            File(out, f.name).writeText(sb.toString())
        }
        println("Candidates written to ${out.canonicalPath}")
    }

    private data class Example(val file: String, val x: FloatArray, val real: Boolean)

    @Test
    fun trainTuckModel() {
        val labelsFile = File(dir, "jump_labels.csv")
        val report = StringBuilder("# Tuck-jump shape model\n\n")
        val rows = if (labelsFile.isFile) labelsFile.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("file,") }
            .map { it.split(',', limit = 5).map(String::trim) }
            .filter { it.size >= 3 && (it.getOrNull(3) ?: "tuck").contains("tuck", ignoreCase = true) }
        else emptyList()

        val examples = mutableListOf<Example>()
        val unmatched = mutableListOf<String>()
        for ((file, fileRows) in rows.groupBy { it[0] }) {
            val f = File(dir, file)
            if (!f.isFile) { unmatched += "$file: recording not found"; continue }
            val r = load(f)
            for (row in fileRows) {
                val at = r.firstSample + (row[1].toDouble() * 1000).toLong()
                val c = r.candidates.minByOrNull { kotlin.math.abs(it.takeoff - at) }
                if (c == null || kotlin.math.abs(c.takeoff - at) > MATCH_MS) { unmatched += "$file ${row[1]} s: no judged take-off near it"; continue }
                val x = JumpShape.features(r.buffer, c.takeoff, c.impact)
                if (x == null) { unmatched += "$file ${row[1]} s: not enough motion around it"; continue }
                examples += Example(file, x, row[2].equals("real", ignoreCase = true))
            }
        }
        val nReal = examples.count { it.real }
        val nNot = examples.size - nReal
        report.append("Labelled tuck movements: $nReal real, $nNot not a jump (from ${examples.map { it.file }.distinct().size} recordings)\n")
        if (unmatched.isNotEmpty()) report.append("Not used: ${unmatched.size}\n" + unmatched.joinToString("") { "- $it\n" })

        if (nReal < MIN_PER_CLASS || nNot < MIN_PER_CLASS) {
            report.append("\nNot enough labels to train (need $MIN_PER_CLASS of each). No model written.\n")
            finish(report)
            return
        }

        // Held out one recording at a time: what the model does on movements it never saw
        val files = examples.map { it.file }.distinct()
        val heldOut = mutableListOf<Pair<Float, Boolean>>()
        if (files.size >= 2) {
            for (f in files) {
                val m = fit(examples.filter { it.file != f }, 0.5f).first
                examples.filter { it.file == f }.forEach { heldOut += m.pReal(it.x) to it.real }
            }
        }
        // Cut-off: keep at least TARGET_REAL_KEPT of real tucks counting, stop as many others as that allows
        val threshold = if (heldOut.isEmpty()) 0.5f else {
            val realP = heldOut.filter { it.second }.map { it.first }.sorted()
            realP[((1f - TARGET_REAL_KEPT) * realP.size).toInt().coerceIn(0, realP.size - 1)]
        }
        val model = fit(examples, threshold)
        if (heldOut.isNotEmpty()) {
            val keptReal = heldOut.count { it.second && it.first >= threshold }
            val stoppedNot = heldOut.count { !it.second && it.first < threshold }
            report.append(String.format(Locale.US,
                "\nHeld-out (each recording tested by a model that never saw it), cut-off %.2f:\n" +
                    "- real tucks still counted: %d of %d\n- non-jumps stopped: %d of %d\n",
                threshold, keptReal, nReal, stoppedNot, nNot))
        }
        writeModel(model.second, threshold, examples.size)
        report.append("\nModel written to build/generated-model/TuckShapeModel.kt\n")
        finish(report)
    }

    private fun finish(report: StringBuilder) {
        File("build/reports").mkdirs()
        File("build/reports/tuck-shape-model.md").writeText(report.toString())
        println(report)
    }

    /** Logistic regression (L2) on standardized features. Returns the model and its parameters. */
    private fun fit(ex: List<Example>, threshold: Float): Pair<JumpShapeModel, FloatArray> {
        val d = JumpShape.SIZE
        val mean = FloatArray(d) { i -> ex.map { it.x[i] }.average().toFloat() }
        val std = FloatArray(d) { i ->
            val m = mean[i]
            sqrt(ex.map { (it.x[i] - m) * (it.x[i] - m) }.average().toFloat()).coerceAtLeast(1e-3f)
        }
        val xs = ex.map { e -> FloatArray(d) { i -> (e.x[i] - mean[i]) / std[i] } }
        val ys = ex.map { if (it.real) 1f else 0f }
        // Balance the classes so the larger one doesn't swamp the other
        val wReal = ex.size / (2f * ex.count { it.real }.coerceAtLeast(1))
        val wNot = ex.size / (2f * ex.count { !it.real }.coerceAtLeast(1))
        val w = FloatArray(d)
        var b = 0f
        val lr = 0.1f
        val l2 = 0.05f
        repeat(3000) {
            val gw = FloatArray(d)
            var gb = 0f
            for (k in xs.indices) {
                var z = b
                for (i in 0 until d) z += w[i] * xs[k][i]
                val p = 1f / (1f + exp(-z))
                val err = (p - ys[k]) * (if (ys[k] > 0.5f) wReal else wNot)
                for (i in 0 until d) gw[i] += err * xs[k][i]
                gb += err
            }
            for (i in 0 until d) w[i] -= lr * (gw[i] / xs.size + l2 * w[i])
            b -= lr * gb / xs.size
        }
        val params = FloatArray(3 * d + 1)
        for (i in 0 until d) { params[i] = mean[i]; params[d + i] = std[i]; params[2 * d + i] = w[i] }
        params[3 * d] = b
        return JumpShapeModel(mean, std, w, b, threshold) to params
    }

    private fun writeModel(p: FloatArray, threshold: Float, n: Int) {
        val d = JumpShape.SIZE
        fun arr(from: Int) = (from until from + d).joinToString(", ") { String.format(Locale.US, "%.6ff", p[it]) }
        val code = """
            |package com.example.smartathlete.tracking
            |
            |/**
            | * Trained tuck-jump shape model ([JumpShape] features), generated by JumpShapeTrainer
            | * from $n labelled movements in Watch/diagnostics/jump_labels.csv.
            | */
            |object TuckShapeModel {
            |    val MODEL: JumpShapeModel? = JumpShapeModel(
            |        mean = floatArrayOf(${arr(0)}),
            |        std = floatArrayOf(${arr(d)}),
            |        weights = floatArrayOf(${arr(2 * d)}),
            |        bias = ${String.format(Locale.US, "%.6ff", p[3 * d])},
            |        threshold = ${String.format(Locale.US, "%.4ff", threshold)},
            |    )
            |}
            |""".trimMargin()
        File("build/generated-model").mkdirs()
        File("build/generated-model/TuckShapeModel.kt").writeText(code)
    }

    companion object {
        /** A label matches the judged take-off nearest to it, within this */
        const val MATCH_MS = 250L
        /** Fewest examples of each kind before a model is trained */
        const val MIN_PER_CLASS = 30
        /** Share of real tucks that must still count on held-out recordings */
        const val TARGET_REAL_KEPT = 0.95f
    }
}
