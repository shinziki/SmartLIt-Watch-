package com.example.smartathlete.tracking

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.zip.GZIPOutputStream

/**
 * Hands the debug recordings of [DiagnosticRecorder] to the phone over Bluetooth, so a tester
 * away from a PC can send them in (the phone uploads them to the backend). DEBUG BUILDS
 * ONLY: it exists only where a DiagnosticRecorder does, and BleGattServerManager adds its
 * characteristic (0000FFB7) only then.
 *
 * The phone writes commands to the characteristic and reads the answer back in chunks:
 *   "LIST"         answer = JSON {"ok":true,"files":[{"name","size","sid","title"}…]}
 *                  or {"ok":false,"why":"session"} while a session runs
 *   "OPEN:<name>"  answer = JSON header {"ok","name","size","sha256","gz"} + '\n' +
 *                  the file gzip-compressed (the CSV itself is never changed; sha256 is
 *                  of the uncompressed file, so the receiver can check it got it exactly)
 *   "SEEK:<n>"     the next read returns chunk n (after a lost or out-of-order read)
 * Each read returns [status 1 byte][chunk index 4][chunk count 4][up to CHUNK bytes]:
 * status 'D' = a chunk, then the next read returns the following one; 'W' = still
 * preparing, read again; 'E' = nothing to read (no command yet, or past the end).
 * A long read (small MTU) continuing at offset > 0 gets the rest of the same answer.
 *
 * Nothing leaves the watch while a session runs ([DiagnosticRecorder.session] is set), and
 * the file still being written is never listed. Work is done on its own thread, never on
 * the sensor thread; while it runs no sensors are recording anyway.
 */
class DiagnosticExport(private val recorder: DiagnosticRecorder) {

    companion object {
        private const val TAG = "DiagnosticExport"
        /** Payload bytes per read: header + chunk fit the 512-byte MTU the phone asks for */
        const val CHUNK = 500
        const val HEADER = 9
        /** A file bigger than this isn't sent (memory); ~2 h of recording */
        private const val MAX_FILE_BYTES = 64L * 1024 * 1024

        /** A JSON string literal (or null) */
        fun json(s: String?): String {
            if (s == null) return "null"
            val b = StringBuilder(s.length + 2).append('"')
            for (c in s) {
                when {
                    c == '"' -> b.append("\\\"")
                    c == '\\' -> b.append("\\\\")
                    c == '\n' -> b.append("\\n")
                    c == '\r' -> b.append("\\r")
                    c == '\t' -> b.append("\\t")
                    c < ' ' -> b.append(String.format("\\u%04x", c.code))
                    else -> b.append(c)
                }
            }
            return b.append('"').toString()
        }

        /** Reads one string field of a flat JSON object written by [json] */
        internal fun jsonField(obj: String, key: String): String? {
            val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(null|\"((?:[^\"\\\\]|\\\\.)*)\")").find(obj)
                ?: return null
            val raw = m.groupValues[2].takeIf { m.groupValues[1] != "null" } ?: return null
            return raw.replace(Regex("\\\\u([0-9a-fA-F]{4})")) { it.groupValues[1].toInt(16).toChar().toString() }
                .replace("\\n", "\n").replace("\\r", "\r").replace("\\t", "\t")
                .replace("\\\"", "\"").replace("\\\\", "\\")
        }
    }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "diag-export").apply { isDaemon = true } }
    private val lock = Any()

    /** The answer being read out, or null while it is being prepared / before any command */
    private var blob: ByteArray? = null
    private var preparing = false
    private var cursor = 0
    /** Last read answer, for long reads continuing at an offset */
    private var lastAnswer = ByteArray(0)
    /** Bumped by every command, so a slow older one can't replace a newer answer */
    private var generation = 0

    private val sessionRunning: Boolean get() = recorder.session != null

    /** A command written by the phone. Returns at once; the answer is prepared in the background. */
    fun command(text: String) {
        val cmd = text.trim()
        when {
            cmd == "LIST" -> prepare { listing() }
            cmd.startsWith("OPEN:") -> {
                val name = cmd.substringAfter("OPEN:")
                prepare { open(name) }
            }
            cmd.startsWith("SEEK:") -> synchronized(lock) {
                cursor = cmd.substringAfter("SEEK:").toIntOrNull()?.coerceAtLeast(0) ?: cursor
            }
            else -> Log.w(TAG, "Unknown command '$cmd'")
        }
    }

    /** Answer to a read request at [offset] (see the class comment for the format). */
    fun read(offset: Int): ByteArray = synchronized(lock) {
        if (offset > 0) {
            return if (offset >= lastAnswer.size) ByteArray(0) else lastAnswer.copyOfRange(offset, lastAnswer.size)
        }
        val b = blob
        val answer = when {
            preparing -> frame('W', 0, 0, null, 0, 0)
            b == null -> frame('E', 0, 0, null, 0, 0)
            else -> {
                val count = chunkCount(b.size)
                if (cursor >= count) {
                    frame('E', cursor, count, null, 0, 0)
                } else {
                    val from = cursor * CHUNK
                    val to = minOf(b.size, from + CHUNK)
                    frame('D', cursor++, count, b, from, to)
                }
            }
        }
        lastAnswer = answer
        answer
    }

    private fun chunkCount(size: Int) = maxOf(1, (size + CHUNK - 1) / CHUNK)

    private fun frame(status: Char, index: Int, count: Int, src: ByteArray?, from: Int, to: Int): ByteArray {
        val out = ByteArray(HEADER + (to - from))
        out[0] = status.code.toByte()
        putInt(out, 1, index)
        putInt(out, 5, count)
        if (src != null) System.arraycopy(src, from, out, HEADER, to - from)
        return out
    }

    private fun putInt(a: ByteArray, at: Int, v: Int) {
        a[at] = (v ushr 24).toByte(); a[at + 1] = (v ushr 16).toByte()
        a[at + 2] = (v ushr 8).toByte(); a[at + 3] = v.toByte()
    }

    private fun prepare(make: () -> ByteArray) {
        val gen = synchronized(lock) {
            preparing = true
            blob = null
            cursor = 0
            ++generation
        }
        worker.execute {
            val result = try {
                make()
            } catch (e: Throwable) {
                Log.w(TAG, "Could not prepare the answer", e)
                "{\"ok\":false,\"why\":\"error\"}".toByteArray(Charsets.UTF_8)
            }
            synchronized(lock) {
                if (gen == generation) {
                    blob = result
                    cursor = 0
                    preparing = false
                }
            }
        }
    }

    private fun refused(): ByteArray? =
        if (sessionRunning) "{\"ok\":false,\"why\":\"session\"}".toByteArray(Charsets.UTF_8) else null

    /** Finished recordings, oldest first */
    private fun finishedFiles(): List<File> {
        recorder.awaitWrites()
        val open = recorder.openFileName
        return recorder.folder.listFiles { f -> f.isFile && f.name.endsWith(".csv") && f.name != open }
            ?.sortedBy { it.name } ?: emptyList()
    }

    private fun sessionNote(csv: File): String? {
        val note = File(csv.parentFile, csv.name.removeSuffix(".csv") + DiagnosticRecorder.SESSION_SUFFIX)
        return try { if (note.isFile) note.readText() else null } catch (_: Exception) { null }
    }

    internal fun listing(): ByteArray {
        refused()?.let { return it }
        val items = finishedFiles().joinToString(",") { f ->
            val note = sessionNote(f)
            "{\"name\":${json(f.name)},\"size\":${f.length()}," +
                "\"sid\":${json(note?.let { jsonField(it, "sid") })}," +
                "\"title\":${json(note?.let { jsonField(it, "title") })}}"
        }
        return "{\"ok\":true,\"files\":[$items]}".toByteArray(Charsets.UTF_8)
    }

    internal fun open(name: String): ByteArray {
        refused()?.let { return it }
        // Only a finished recording, by its plain name (no paths)
        val f = finishedFiles().firstOrNull { it.name == name }
            ?: return "{\"ok\":false,\"why\":\"not_found\"}".toByteArray(Charsets.UTF_8)
        if (f.length() > MAX_FILE_BYTES) return "{\"ok\":false,\"why\":\"too_big\"}".toByteArray(Charsets.UTF_8)
        val raw = f.readBytes()
        val sha = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        val gz = ByteArrayOutputStream(raw.size / 3 + 64).also { bos ->
            GZIPOutputStream(bos).use { it.write(raw) }
        }.toByteArray()
        val header = "{\"ok\":true,\"name\":${json(f.name)},\"size\":${raw.size}," +
            "\"sha256\":\"$sha\",\"gz\":${gz.size}}\n"
        val h = header.toByteArray(Charsets.UTF_8)
        return ByteArray(h.size + gz.size).also {
            System.arraycopy(h, 0, it, 0, h.size)
            System.arraycopy(gz, 0, it, h.size, gz.size)
        }
    }
}
