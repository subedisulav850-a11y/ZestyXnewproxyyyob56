// Kotlin, Android 8+, text renderings of flows / TCP streams shared by the viewer, copy actions and exporter
package com.zesty.capture.core

import com.zesty.capture.model.Flow
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

object FlowText {
    fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) { val v = x.toInt() and 0xff; sb.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 15]) }
        return sb.toString()
    }

    fun base64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)

    /** File extension for a stored body. */
    fun ext(contentType: String, bytes: ByteArray?): String {
        val ct = contentType.lowercase()
        return when {
            ct.contains("json") -> "json"
            ct.contains("html") -> "html"
            ct.contains("xml") -> "xml"
            ct.startsWith("image/png") -> "png"
            ct.startsWith("image/jpeg") -> "jpg"
            ct.startsWith("image/webp") -> "webp"
            ct.contains("protobuf") -> "pb"
            bytes != null && bytes.isNotEmpty() && BodyView.looksText(ct, bytes) -> "txt"
            else -> "bin"
        }
    }

    /** Body as text for clipboard: pretty JSON when it is JSON, UTF-8 when textual, otherwise null (caller falls back to hex). */
    fun bodyText(bytes: ByteArray, contentType: String): String? {
        if (!BodyView.looksText(contentType, bytes)) return null
        val t = String(bytes, Charsets.UTF_8)
        return BodyView.prettyJsonOrNull(t) ?: t
    }

    /** Chronological transcript of a TCP stream: header line per record, then text or hex dump of the payload. */
    fun transcript(recs: List<TcpRecord>, startedAt: Long, perRecordBytes: Int = 4096, maxChars: Int = 600_000): String {
        val sb = StringBuilder()
        var i = 0
        for (r in recs) {
            i++
            val dt = if (startedAt > 0) "+%.3fs".format(Locale.US, (r.ts - startedAt) / 1000.0) else ""
            sb.append("#").append(i).append(if (r.up) "  ↑ app→server  " else "  ↓ server→app  ")
                .append(r.data.size).append(" B  ").append(dt).append('\n')
            val shown = if (r.data.size > perRecordBytes) r.data.copyOf(perRecordBytes) else r.data
            if (BodyView.looksText("", shown) && shown.isNotEmpty() && shown.count { it.toInt() == 0 } == 0) {
                sb.append(String(shown, Charsets.UTF_8).trimEnd()).append('\n')
                if (r.data.size > perRecordBytes) sb.append("… ").append(r.data.size - perRecordBytes).append(" more bytes\n")
            } else {
                sb.append(BodyView.hexDump(shown, perRecordBytes))
                if (r.data.size > perRecordBytes) sb.append("… ").append(r.data.size - perRecordBytes).append(" more bytes\n")
            }
            sb.append('\n')
            if (sb.length > maxChars) { sb.append("… transcript truncated (use Save for the full stream)\n"); break }
        }
        return sb.toString()
    }

    /** One-file report of a flow: everything the viewer shows, in plain text. */
    fun report(f: Flow, req: ByteArray?, res: ByteArray?, recs: List<TcpRecord>): String {
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("${f.method} ${f.url}")
        sb.appendLine("app=${f.appPackage} kind=${f.kind} status=${f.statusCode} started=${df.format(Date(f.startedAt))} duration=${f.durationMs}ms")
        if (f.dstIp.isNotEmpty()) sb.appendLine("dst=${f.dstIp}:${f.port}")
        if (f.tlsProtocol.isNotEmpty()) sb.appendLine("tls=${f.tlsProtocol} cipher=${f.tlsCipher}")
        if (f.note.isNotEmpty()) sb.appendLine("note=${f.note}")
        if (f.error.isNotEmpty()) sb.appendLine("error=${f.error}")
        if (!f.isTcp) {
            sb.appendLine("\n=== REQUEST ===")
            sb.appendLine("${f.method} ${f.target} ${f.httpVersion}")
            f.reqHeaders.forEach { sb.appendLine("${it.name}: ${it.value}") }
            sb.appendLine()
            sb.appendLine(bodyBlock(req, f.reqHeader("Content-Type") ?: ""))
            sb.appendLine("\n=== RESPONSE ===")
            sb.appendLine("${f.httpVersion} ${f.statusCode} ${f.statusText}")
            f.resHeaders.forEach { sb.appendLine("${it.name}: ${it.value}") }
            sb.appendLine()
            sb.appendLine(bodyBlock(res, f.resHeader("Content-Type") ?: ""))
        }
        if (recs.isNotEmpty()) {
            sb.appendLine("\n=== STREAM (${recs.size} records) ===")
            sb.append(transcript(recs, f.startedAt, perRecordBytes = 1 shl 20, maxChars = Int.MAX_VALUE))
        }
        return sb.toString()
    }

    private fun bodyBlock(b: ByteArray?, ct: String): String {
        if (b == null) return "(no body)"
        return bodyText(b, ct) ?: BodyView.hexDump(b, 1 shl 20)
    }
}
