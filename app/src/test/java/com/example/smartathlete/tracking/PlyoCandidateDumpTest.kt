package com.example.smartathlete.tracking

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Rehearsal / tuning aid: replays every plyo recording in Watch/diagnostics and writes, per
 * recording, every note the watch would have made (detector judgements with their numbers,
 * then the tracker's verdict), one per line, to app/build/plyo-dump/<recording>.tsv:
 *
 *   segment  drill  seconds-from-recording-start  kind  message
 *
 * Use it to read a rehearsal rep by rep ("which reps counted, which were turned down, why").
 *   ./gradlew :app:testDebugUnitTest --tests "*PlyoCandidateDumpTest*"
 * Only one file: -Dplyo.only=20261202-154208
 */
class PlyoCandidateDumpTest {
    @Test
    fun dump() {
        val dir = File(System.getProperty("diagnostics.dir") ?: System.getenv("DIAG_DIR") ?: "../diagnostics")
        assumeTrue("no recordings in ${dir.canonicalPath}", dir.isDirectory)
        val only = System.getProperty("plyo.only")?.takeIf { it.isNotBlank() }
        val out = File("build/plyo-dump").apply { mkdirs() }
        val files = dir.listFiles { f -> f.name.endsWith("_plyo.csv") && (only == null || only in f.name) }!!.sortedBy { it.name }
        for (f in files) {
            val first = f.useLines { ls -> ls.firstOrNull { it.startsWith("S,") }?.split(',')?.get(1)?.toLong() } ?: continue
            val rec = ReplayHarness.replay(f)
            val sb = StringBuilder()
            for (s in rec.segments) {
                for ((kind, msg) in s.notes) {
                    // Detector lines carry "t0=<ms>"; others are stamped by the nearest one before them
                    val t0 = Regex("t0=(\\d+)").find(msg)?.groupValues?.get(1)?.toLong()
                    val secs = t0?.let { "%.2f".format((it - first) / 1000.0) } ?: ""
                    sb.append(s.index).append('\t').append(s.drill ?: "").append('\t').append(secs).append('\t')
                        .append(kind).append('\t').append(msg.replace('\t', ' ')).append('\n')
                }
                sb.append(s.index).append('\t').append(s.drill ?: "").append("\t\tsegment_total\tcounted=")
                    .append(s.counted).append(" pending=").append(s.pendingJumps).append('\n')
            }
            File(out, f.name.removeSuffix(".csv") + ".tsv").writeText(sb.toString())
            println("${f.name}: " + rec.segments.joinToString { "#${it.index} ${it.drill}: ${it.counted}" })
        }
    }
}
