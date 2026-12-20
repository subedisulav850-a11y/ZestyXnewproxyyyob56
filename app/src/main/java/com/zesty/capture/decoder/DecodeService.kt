// Kotlin, Android 8+, decoder entry points used by the Decoder tab, flow viewer and session export
package com.zesty.capture.decoder

import org.json.JSONObject

object DecodeService {
    const val MAX_INPUT = 16 * 1024 * 1024
    private const val MAX_JSON_CHARS = 2_000_000

    class Outcome(val doc: JSONObject, val summary: List<String>, val format: String, val via: String) {
        /** Complete pretty-printed document (used for Save / Copy). */
        val fullJson: String by lazy { doc.toString(2) }
        /** Same, cut for on-screen display. */
        val json: String get() =
            if (fullJson.length > MAX_JSON_CHARS) fullJson.substring(0, MAX_JSON_CHARS) + "\n… (display truncated, use Save/Copy for the full document)" else fullJson
        fun text(): String = buildString {
            appendLine("input: $via")
            summary.forEach { appendLine(it) }
            appendLine()
            append(json)
        }
    }

    /** Strict hex / base64 text, as typed or pasted in the Decoder tab. Throws IllegalArgumentException on bad input. */
    fun decodeText(text: String): Outcome {
        val data = DecoderCore.parseInput(text)
        return run(data, "hex/base64 text")
    }

    /**
     * Raw bytes from a capture. Tries the bytes as-is and, when the body is printable text, as hex/base64 text,
     * and keeps whichever decodes into the more structured result. Ties go to the raw bytes.
     */
    fun decodeBytes(raw: ByteArray): Outcome {
        val data = if (raw.size > MAX_INPUT) raw.copyOf(MAX_INPUT) else raw
        val direct = run(data, if (raw.size > MAX_INPUT) "raw bytes (first 16 MB)" else "raw bytes")
        val asText = printableAscii(data) ?: return direct
        val inner = try { DecoderCore.parseInput(asText) } catch (_: Exception) { null } ?: return direct
        if (inner.contentEquals(data)) return direct
        val viaText = try { run(inner, "hex/base64 text inside body") } catch (_: Exception) { return direct }
        return if (score(viaText.doc) > score(direct.doc)) viaText else direct
    }

    private fun run(data: ByteArray, via: String): Outcome {
        val (doc, lines) = DecoderCore.decode(data, sourceKind = "capture")
        val fmt = doc.optJSONArray("frames")?.optJSONObject(0)?.optString("format") ?: "?"
        return Outcome(doc, lines, fmt, via)
    }

    private fun printableAscii(b: ByteArray): String? {
        if (b.isEmpty() || b.size > 4 * 1024 * 1024) return null
        for (x in b) {
            val c = x.toInt() and 0xff
            if (c > 126 || (c < 32 && c != 9 && c != 10 && c != 13)) return null
        }
        return String(b, Charsets.US_ASCII).trim().ifEmpty { null }
    }

    private fun score(doc: JSONObject): Double {
        val frames = doc.optJSONArray("frames") ?: return 0.0
        if (frames.length() == 0) return 0.0
        var sum = 0.0
        for (i in 0 until frames.length()) {
            sum += when (frames.optJSONObject(i)?.optString("format")) {
                "protobuf", "json" -> 3.0
                "protobuf_partial" -> 1.5
                "text" -> 1.0
                else -> 0.0
            }
        }
        return sum / frames.length()
    }
}
