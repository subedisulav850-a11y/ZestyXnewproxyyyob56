// Kotlin, Android 8+, raw TCP stream log: [dir:1][epoch_ms:8][len:4][payload] records, one file per flow
package com.zesty.capture.core

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

class TcpRecord(val up: Boolean, val ts: Long, val data: ByteArray)

/** Thread-safe: the upstream and downstream pump threads both append here. Payload storage is capped at [limit]. */
class TcpLogWriter(private val file: File, private val limit: Long) {
    private val lock = Any()
    private var fos: FileOutputStream? = null
    private var stored = 0L
    var upTotal = 0L; private set
    var downTotal = 0L; private set
    var messages = 0; private set
    var truncated = false; private set

    fun write(up: Boolean, b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        synchronized(lock) {
            if (up) upTotal += len else downTotal += len
            messages++
            val room = limit - stored
            if (room <= 0) { truncated = true; return }
            val n = minOf(room, len.toLong()).toInt()
            if (n < len) truncated = true
            try {
                if (fos == null) { file.parentFile?.mkdirs(); fos = FileOutputStream(file) }
                val hdr = ByteBuffer.allocate(13).put((if (up) 1 else 0).toByte()).putLong(System.currentTimeMillis()).putInt(n).array()
                fos!!.write(hdr); fos!!.write(b, off, n); fos!!.flush()
                stored += n
            } catch (_: Exception) { truncated = true }
        }
    }

    fun close() { synchronized(lock) { try { fos?.close() } catch (_: Exception) {}; fos = null } }
}

object TcpLog {
    private const val MAX_RECORD = 16 * 1024 * 1024

    /** Reads at most [maxBytes] of payload; a half-written trailing record is ignored. */
    fun read(file: File, maxBytes: Long = 32L * 1024 * 1024): List<TcpRecord> {
        if (!file.exists()) return emptyList()
        val out = ArrayList<TcpRecord>()
        var total = 0L
        try {
            DataInputStream(BufferedInputStream(file.inputStream(), 65536)).use { d ->
                while (total < maxBytes) {
                    val dir = d.read(); if (dir < 0) break
                    val ts = d.readLong(); val len = d.readInt()
                    if (len < 0 || len > MAX_RECORD) break
                    val buf = ByteArray(len); d.readFully(buf)
                    out.add(TcpRecord(dir == 1, ts, buf)); total += len
                }
            }
        } catch (_: EOFException) { } catch (_: Exception) { }
        return out
    }

    fun reassemble(recs: List<TcpRecord>, up: Boolean): ByteArray {
        var n = 0
        for (r in recs) if (r.up == up) n += r.data.size
        val out = ByteArray(n); var p = 0
        for (r in recs) if (r.up == up) { System.arraycopy(r.data, 0, out, p, r.data.size); p += r.data.size }
        return out
    }
}
