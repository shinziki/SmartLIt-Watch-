package com.example.smartathlete.tracking

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * A real recording from Watch/diagnostics goes through the export the way the phone reads
 * it over Bluetooth (DiagnosticExport + mobile lib/watchDiagnostics.ts) and comes out
 * byte-identical.
 */
class DiagnosticExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun realRecording(): File {
        val f = File("../diagnostics").listFiles { x -> x.name.matches(Regex("""\d{8}-\d{6}_.*\.csv""")) }
            ?.maxByOrNull { it.length() }
        assumeTrue("no recordings in Watch/diagnostics", f != null)
        return f!!
    }

    private fun int(a: ByteArray, at: Int) =
        ((a[at].toInt() and 0xff) shl 24) or ((a[at + 1].toInt() and 0xff) shl 16) or
            ((a[at + 2].toInt() and 0xff) shl 8) or (a[at + 3].toInt() and 0xff)

    /** Reads one answer the way the phone does; [mtu] < 512 exercises long reads at an offset. */
    private fun readAll(export: DiagnosticExport, mtu: Int = 512, dropEvery: Int = 0): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var expect = 0
        var count = -1
        var reads = 0
        while (count < 0 || expect < count) {
            // One GATT read: the first (mtu - 1) bytes, then read-blob requests while full
            var answer = export.read(0)
            if (answer.size >= mtu - 1) {
                answer = answer.copyOf(mtu - 1)
                while (true) {
                    val more = export.read(answer.size)
                    val part = more.copyOf(minOf(more.size, mtu - 1))
                    answer += part
                    if (part.size < mtu - 1) break
                }
            }
            reads++
            when (answer[0].toInt().toChar()) {
                'W' -> { Thread.sleep(5); continue }
                'E' -> error("nothing to read at chunk $expect")
            }
            // A lost answer: the watch moved on, the phone asks for its chunk again
            if (dropEvery > 0 && reads % dropEvery == 0) {
                export.command("SEEK:$expect")
                continue
            }
            val index = int(answer, 1)
            count = int(answer, 5)
            if (index != expect) { export.command("SEEK:$expect"); continue }
            out.write(answer, DiagnosticExport.HEADER, answer.size - DiagnosticExport.HEADER)
            expect++
        }
        return out.toByteArray()
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun setup(): Triple<DiagnosticRecorder, DiagnosticExport, File> {
        val src = realRecording()
        val dir = tmp.newFolder("diagnostics")
        val copy = File(dir, src.name).also { src.copyTo(it) }
        File(dir, src.name.removeSuffix(".csv") + DiagnosticRecorder.SESSION_SUFFIX)
            .writeText("{\"sid\":\"run-42\",\"title\":\"Plyo \\\"QA\\\" day\"}")
        val rec = DiagnosticRecorder.inFolder(dir)
        return Triple(rec, DiagnosticExport(rec), copy)
    }

    private fun fetch(export: DiagnosticExport, name: String, mtu: Int = 512, dropEvery: Int = 0): ByteArray {
        export.command("OPEN:$name")
        val blob = readAll(export, mtu, dropEvery)
        val nl = blob.indexOf('\n'.code.toByte())
        val header = String(blob, 0, nl, Charsets.UTF_8)
        assertTrue(header, header.contains("\"ok\":true"))
        val gz = blob.copyOfRange(nl + 1, blob.size)
        assertEquals(Regex("\"gz\":(\\d+)").find(header)!!.groupValues[1].toInt(), gz.size)
        val raw = GZIPInputStream(gz.inputStream()).readBytes()
        assertEquals(DiagnosticExport.jsonField(header, "sha256"), sha256(raw))
        return raw
    }

    /** Every chunk frame of one answer, exactly as the watch sends them */
    private fun frames(export: DiagnosticExport, command: String): List<ByteArray> {
        export.command(command)
        val out = mutableListOf<ByteArray>()
        var count = -1
        while (count < 0 || out.size < count) {
            val f = export.read(0)
            if (f[0].toInt().toChar() == 'W') { Thread.sleep(5); continue }
            count = int(f, 5)
            out += f
        }
        return out
    }

    /**
     * Leaves the watch's real frames for a real recording in app/build/diag-frames, for the
     * phone + web check: node Mobile/scripts/test-watch-diagnostics.mjs
     */
    @Test
    fun writesFramesForThePhoneAndWebCheck() {
        val (_, export, file) = setup()
        val out = File("build/diag-frames").apply { deleteRecursively(); mkdirs() }
        val b64 = java.util.Base64.getEncoder()
        File(out, "list.frames").writeText(frames(export, "LIST").joinToString("\n") { b64.encodeToString(it) })
        File(out, "open.frames").writeText(frames(export, "OPEN:${file.name}").joinToString("\n") { b64.encodeToString(it) })
        File(out, "source.txt").writeText(File("../diagnostics", file.name).canonicalPath)
    }

    @Test
    fun listsFinishedRecordingsWithTheirSession() {
        val (_, export, file) = setup()
        export.command("LIST")
        val listing = String(readAll(export), Charsets.UTF_8)
        assertTrue(listing, listing.startsWith("{\"ok\":true"))
        assertTrue(listing, listing.contains("\"name\":\"${file.name}\",\"size\":${file.length()}"))
        assertTrue(listing, listing.contains("\"sid\":\"run-42\""))
        assertTrue(listing, listing.contains("\"title\":\"Plyo \\\"QA\\\" day\""))
    }

    @Test
    fun realRecordingArrivesByteIdentical() {
        val (_, export, file) = setup()
        assertArrayEquals(file.readBytes(), fetch(export, file.name))
    }

    @Test
    fun smallMtuAndLostReadsStillArriveByteIdentical() {
        val (_, export, file) = setup()
        assertArrayEquals(file.readBytes(), fetch(export, file.name, mtu = 23, dropEvery = 7))
    }

    @Test
    fun nothingIsHandedOutDuringASession() {
        val (rec, export, file) = setup()
        rec.session = DiagnosticRecorder.SessionTag("run-43", "Live")
        export.command("LIST")
        assertEquals("{\"ok\":false,\"why\":\"session\"}", String(readAll(export), Charsets.UTF_8))
        export.command("OPEN:${file.name}")
        assertEquals("{\"ok\":false,\"why\":\"session\"}", String(readAll(export), Charsets.UTF_8))
        rec.session = null
        assertArrayEquals(file.readBytes(), fetch(export, file.name))
    }

    @Test
    fun onlyPlainNamesOfFinishedRecordings() {
        val (rec, export, file) = setup()
        export.command("OPEN:../${file.name}")
        assertTrue(String(readAll(export), Charsets.UTF_8).contains("not_found"))
        // The file being written now is neither listed nor sent
        rec.begin("plyo", emptyMap())
        rec.event(1, "test", "x")
        val open = rec.openFileName!!
        rec.event(2, "test", "y")
        export.command("LIST")
        assertTrue(!String(readAll(export), Charsets.UTF_8).contains(open))
        export.command("OPEN:$open")
        assertTrue(String(readAll(export), Charsets.UTF_8).contains("not_found"))
        rec.end()
    }
}
