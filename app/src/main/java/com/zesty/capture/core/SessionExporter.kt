// Kotlin, Android 8+, exports the whole current session (HTTP + TCP) to /storage/emulated/0/ZestyXProxy/sessions
package com.zesty.capture.core

import android.content.Context
import com.zesty.capture.decoder.DecodeService
import com.zesty.capture.model.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object SessionExporter {
    class Result(val dir: File, val zip: File?, val flows: Int, val tcp: Int, val decoded: Int, val note: String)

    /**
     * Layout under ZestyXProxy/sessions/<id>/ (and <id>.zip next to it):
     *   session.json   meta + every flow (HTTP and TCP)      summary.txt   one line per flow
     *   session.har    HTTP flows only (HAR 1.2)
     *   bodies/<flow>.req.<ext>, .res.<ext>   bodies with Content-Encoding undone
     *   tcp/<flow>.txt  transcript   tcp/<flow>.up.bin, .down.bin  reassembled directions
     *   decoded/<flow>.<req|res|up|down>.json  output of the AES/protobuf decoder (when [withDecode])
     */
    fun export(ctx: Context, withDecode: Boolean, progress: (Int, Int, String) -> Unit): Result {
        val meta = FlowStore.current ?: throw IllegalStateException("No session to export")
        val flows = FlowStore.snapshot()
        if (flows.isEmpty()) throw IllegalStateException("Session has no captures")

        val stage = File(ctx.cacheDir, "export_stage/${meta.id}")
        stage.deleteRecursively(); stage.mkdirs()
        val bodies = File(stage, "bodies").also { it.mkdirs() }
        val tcpDir = File(stage, "tcp").also { it.mkdirs() }
        val decDir = File(stage, "decoded").also { it.mkdirs() }

        var tcpCount = 0; var decodedCount = 0
        val summary = StringBuilder()
        val flowsJson = JSONArray()
        val total = flows.size + 2
        var done = 0
        val notes = ArrayList<String>()

        for (f in flows) {
            progress(done, total, "flow ${f.id}")
            val j = f.toJson()
            val recs = if (f.msgCount > 0) TcpLog.read(FlowStore.tcpFile(f.id)) else emptyList()

            var req: ByteArray? = null; var res: ByteArray? = null
            if (!f.isTcp) {
                req = BodyView.loadDecoded(FlowStore.bodyFile(f.id, true), f.reqHeader("Content-Encoding"), 64L shl 20)
                res = BodyView.loadDecoded(FlowStore.bodyFile(f.id, false), f.resHeader("Content-Encoding"), 64L shl 20)
                req?.takeIf { it.isNotEmpty() }?.let { File(bodies, "${f.id}.req.${FlowText.ext(f.reqHeader("Content-Type") ?: "", it)}").writeBytes(it) }
                res?.takeIf { it.isNotEmpty() }?.let { File(bodies, "${f.id}.res.${FlowText.ext(f.resHeader("Content-Type") ?: "", it)}").writeBytes(it) }
                if (withDecode) {
                    req?.takeIf { it.isNotEmpty() }?.let { if (decodeTo(File(decDir, "${f.id}.req.json"), it)) decodedCount++ }
                    res?.takeIf { it.isNotEmpty() }?.let { if (decodeTo(File(decDir, "${f.id}.res.json"), it)) decodedCount++ }
                }
            }
            if (recs.isNotEmpty()) {
                tcpCount++
                File(tcpDir, "${f.id}.txt").writeText(FlowText.transcript(recs, f.startedAt, perRecordBytes = 1 shl 20, maxChars = Int.MAX_VALUE), Charsets.UTF_8)
                val up = TcpLog.reassemble(recs, true); val down = TcpLog.reassemble(recs, false)
                if (up.isNotEmpty()) File(tcpDir, "${f.id}.up.bin").writeBytes(up)
                if (down.isNotEmpty()) File(tcpDir, "${f.id}.down.bin").writeBytes(down)
                if (withDecode) {
                    if (up.isNotEmpty() && decodeTo(File(decDir, "${f.id}.up.json"), up)) decodedCount++
                    if (down.isNotEmpty() && decodeTo(File(decDir, "${f.id}.down.json"), down)) decodedCount++
                }
            }
            flowsJson.put(j)
            summary.append(String.format("%5d  %-4s %-5s %s  ↑%d ↓%d%s%n", f.id, f.method, if (f.statusCode > 0) f.statusCode.toString() else "-",
                f.url, f.reqBodySize, f.resBodySize, if (f.error.isNotEmpty()) "  ERR ${f.error}" else ""))
            done++
        }

        progress(done, total, "HAR")
        try { FlowStore.exportHar(File(stage, "session.har")) } catch (e: Exception) { notes.add("HAR failed: ${e.message}") }
        done++

        File(stage, "session.json").writeText(
            JSONObject().put("session", meta.toJson()).put("exportedAt", System.currentTimeMillis())
                .put("decoded", withDecode).put("flows", flowsJson).toString(2)
        )
        File(stage, "summary.txt").writeText(summary.toString())

        progress(done, total, "zip")
        val zipStage = File(ctx.cacheDir, "export_stage/${meta.id}.zip")
        ZipOutputStream(zipStage.outputStream().buffered()).use { z ->
            stage.walkTopDown().filter { it.isFile }.forEach { f ->
                z.putNextEntry(ZipEntry("${meta.id}/" + f.relativeTo(stage).path.replace('\\', '/')))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        done++

        progress(done, total, "writing to ${ExportDir.ROOT_PATH}")
        val d = ExportDir.saveTree(stage, "sessions/${meta.id}").getOrElse { stage.deleteRecursively(); zipStage.delete(); throw it }
        val z = ExportDir.saveTree(zipStage, "sessions/${meta.id}.zip").getOrNull()
        if (z == null) notes.add("zip could not be copied")
        stage.deleteRecursively(); zipStage.delete()
        progress(total, total, "done")
        return Result(d, z, flows.size, tcpCount, decodedCount, notes.joinToString("; "))
    }

    /** Writes the decoder output only when the bytes decoded into something structured. */
    private fun decodeTo(out: File, data: ByteArray): Boolean = try {
        val r = DecodeService.decodeBytes(data)
        if (r.format == "bytes") false else { out.writeText(r.doc.toString(2)); true }
    } catch (_: Exception) { false }
}
