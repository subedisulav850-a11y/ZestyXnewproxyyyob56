// Kotlin, Android 8+, request / response / TCP stream / decoded viewer with copy + save actions
package com.zesty.capture.ui

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.zesty.capture.core.BodyView
import com.zesty.capture.core.ExportDir
import com.zesty.capture.core.FlowStore
import com.zesty.capture.core.FlowText
import com.zesty.capture.core.Root
import com.zesty.capture.core.TcpLog
import com.zesty.capture.core.TcpRecord
import com.zesty.capture.databinding.ActivityFlowDetailBinding
import com.zesty.capture.decoder.DecodeService
import com.zesty.capture.model.Flow
import com.zesty.capture.model.Header
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FlowDetailActivity : AppCompatActivity() {
    private lateinit var b: ActivityFlowDetailBinding
    private var flow: Flow? = null
    private var req: ByteArray? = null
    private var res: ByteArray? = null
    private var recs: List<TcpRecord> = emptyList()
    private var bodiesReady = false
    private var decoded: Decoded? = null
    private var decoding = false

    /** Decoder output for each part of the flow; *Json fields hold the complete pretty JSON (null = nothing decodable). */
    private class Decoded(val text: String, val reqJson: String?, val resJson: String?, val upJson: String?, val downJson: String?)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityFlowDetailBinding.inflate(layoutInflater)
        setContentView(b.root)

        val id = intent.getLongExtra("id", -1)
        val f = FlowStore.snapshot().firstOrNull { it.id == id }
        if (f == null) { finish(); return }
        flow = f

        b.btnBack.setOnClickListener { finish() }
        b.tvTitle.text = if (f.isTcp) "${f.method} ${f.host}:${f.port}" else "${f.method} ${f.host}${f.target}"

        val tcp = f.isTcp
        b.tabRequest.visibility = if (tcp) View.GONE else View.VISIBLE
        b.tabResponse.visibility = if (tcp) View.GONE else View.VISIBLE
        b.tabStream.visibility = if (f.msgCount > 0) View.VISIBLE else View.GONE
        b.tabs.addOnButtonCheckedListener { _, checked, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            b.scrOverview.visibility = vis(checked == b.tabOverview.id)
            b.scrRequest.visibility = vis(checked == b.tabRequest.id)
            b.scrResponse.visibility = vis(checked == b.tabResponse.id)
            b.scrStream.visibility = vis(checked == b.tabStream.id)
            b.scrDecoded.visibility = vis(checked == b.tabDecoded.id)
            if (checked == b.tabDecoded.id) ensureDecoded(null)
        }
        b.tabs.check(if (tcp && f.msgCount > 0) b.tabStream.id else b.tabOverview.id)

        b.tvOverview.text = overview(f)
        b.tvReqHeaders.text = headersText("${f.method} ${f.target} ${f.httpVersion}", f.reqHeaders)
        b.tvResHeaders.text = if (f.statusCode > 0) headersText("${f.httpVersion} ${f.statusCode} ${f.statusText}", f.resHeaders) else "(no response)"
        b.tvReqBody.text = "loading…"; b.tvResBody.text = "loading…"; b.tvStream.text = "loading…"

        b.btnCopy.setOnClickListener { showCopyMenu(it) }
        b.btnSave.setOnClickListener { showSaveMenu(it) }
        b.btnCurl.setOnClickListener {
            if (f.isTcp) ExportUi.toast(this, "cURL only applies to HTTP flows")
            else lifecycleScope.launch { ExportUi.copy(this@FlowDetailActivity, withContext(Dispatchers.IO) { curl(f) }, "curl") }
        }

        b.progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                if (!f.isTcp) {
                    req = BodyView.loadDecoded(FlowStore.bodyFile(f.id, true), f.reqHeader("Content-Encoding"), 8L shl 20)
                    res = BodyView.loadDecoded(FlowStore.bodyFile(f.id, false), f.resHeader("Content-Encoding"), 8L shl 20)
                }
                if (f.msgCount > 0) recs = TcpLog.read(FlowStore.tcpFile(f.id))
            }
            bodiesReady = true
            b.progress.visibility = View.INVISIBLE
            b.tvReqBody.text = render(req, f.reqHeader("Content-Type") ?: "", f.reqHeader("Content-Encoding"), f.reqBodySize, f.reqTruncated, "request")
            val ct = f.resHeader("Content-Type") ?: ""
            val r = res
            if (r != null && ct.lowercase().startsWith("image/")) {
                val bmp = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(r, 0, r.size) }
                if (bmp != null) { b.ivImage.setImageBitmap(bmp); b.ivImage.visibility = View.VISIBLE }
            }
            b.tvResBody.text = render(res, ct, f.resHeader("Content-Encoding"), f.resBodySize, f.resTruncated, "response")
            b.tvStream.text = if (recs.isEmpty()) "(no stream data stored)" else
                (if (f.reqTruncated) "[stored stream truncated at the configured limit]\n\n" else "") + FlowText.transcript(recs, f.startedAt)
            if (b.scrDecoded.visibility == View.VISIBLE) ensureDecoded(null)
        }
    }

    private fun vis(on: Boolean) = if (on) View.VISIBLE else View.GONE

    // ---------- overview / render ----------

    private fun headersText(first: String, h: List<Header>) =
        first + "\n" + h.joinToString("\n") { "${it.name}: ${it.value}" }

    private fun overview(f: Flow): String {
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return buildString {
            appendLine("URL      ${f.url}")
            appendLine("Kind     ${if (f.isTcp) "raw TCP stream" else "HTTP"}")
            appendLine("App      ${f.appPackage}")
            if (f.dstIp.isNotEmpty()) appendLine("Dest IP  ${f.dstIp}:${f.port}")
            appendLine("Method   ${f.method}")
            if (!f.isTcp) appendLine("Status   ${if (f.statusCode > 0) "${f.statusCode} ${f.statusText}" else "—"}")
            appendLine("Started  ${df.format(Date(f.startedAt))}")
            appendLine("Duration ${if (f.inProgress) "in progress" else "${f.durationMs} ms"}")
            if (f.firstByteAt > 0) appendLine("TTFB     ${f.firstByteAt - f.startedAt} ms")
            appendLine(if (f.isTcp) "Sent ↑   ${BodyView.human(f.reqBodySize)}" else "Request  ${BodyView.human(f.reqBodySize)}${if (f.reqTruncated) " (stored part truncated)" else ""}")
            appendLine(if (f.isTcp) "Recv ↓   ${BodyView.human(f.resBodySize)}${if (f.resTruncated) " (stored part truncated)" else ""}" else "Response ${BodyView.human(f.resBodySize)}${if (f.resTruncated) " (stored part truncated)" else ""}")
            if (f.msgCount > 0) appendLine("Records  ${f.msgCount}")
            if (f.tlsProtocol.isNotEmpty()) { appendLine("TLS      ${f.tlsProtocol}"); appendLine("Cipher   ${f.tlsCipher}") }
            if (f.note.isNotEmpty()) appendLine("Note     ${f.note}")
            if (f.error.isNotEmpty()) appendLine("Error    ${f.error}")
        }
    }

    private fun render(body: ByteArray?, ct: String, ce: String?, size: Long, trunc: Boolean, side: String): String {
        if (body == null) return if (size == 0L) "(no $side body)" else "(body file missing)"
        val sb = StringBuilder()
        if (trunc) sb.appendLine("[stored body truncated at configured limit]\n")
        if (BodyView.isUnsupportedEncoding(ce)) {
            sb.appendLine("[Content-Encoding: $ce cannot be decoded on-device; showing raw bytes]\n")
            sb.append(BodyView.hexDump(body)); return sb.toString()
        }
        if (BodyView.looksText(ct, body)) {
            val text = String(body, Charsets.UTF_8)
            val shown = if (text.length > 400_000) text.substring(0, 400_000) + "\n… (view truncated)" else text
            sb.append(BodyView.prettyJsonOrNull(shown) ?: shown)
        } else sb.append(BodyView.hexDump(body))
        return sb.toString()
    }

    private fun curl(f: Flow): String {
        val sb = StringBuilder("curl -i -X ${f.method} ${shq(f.url)}")
        for (h in f.reqHeaders) {
            if (h.name.equals("Host", true) || h.name.equals("Content-Length", true)) continue
            sb.append(" \\\n  -H ").append(shq("${h.name}: ${h.value}"))
        }
        val body = req ?: BodyView.loadDecoded(FlowStore.bodyFile(f.id, true), f.reqHeader("Content-Encoding"), 1L shl 20)
        if (body != null && body.isNotEmpty()) {
            if (BodyView.looksText(f.reqHeader("Content-Type") ?: "", body))
                sb.append(" \\\n  --data-raw ").append(shq(String(body, Charsets.UTF_8)))
            else sb.append(" \\\n  # binary request body (${body.size} B): use --data-binary @file")
        }
        return sb.toString()
    }

    private fun shq(s: String) = "'" + s.replace("'", "'\\''") + "'"

    // ---------- decoded tab ----------

    /** Decodes every body / stream of the flow once (off the main thread) and then runs [then] with the result. */
    private fun ensureDecoded(then: ((Decoded) -> Unit)?) {
        decoded?.let { then?.invoke(it); return }
        if (!bodiesReady) { b.tvDecoded.text = "loading…"; if (then != null) ExportUi.toast(this, "Still loading, try again in a moment"); return }
        if (decoding) { if (then != null) ExportUi.toast(this, "Decoding in progress…"); return }
        val f = flow ?: return
        decoding = true
        b.progress.visibility = View.VISIBLE
        b.tvDecoded.text = "decoding…"
        lifecycleScope.launch {
            val d = withContext(Dispatchers.Default) { buildDecoded(f) }
            decoding = false
            decoded = d
            b.progress.visibility = View.INVISIBLE
            b.tvDecoded.text = d.text
            then?.invoke(d)
        }
    }

    private fun buildDecoded(f: Flow): Decoded {
        val sb = StringBuilder()
        fun section(title: String, data: ByteArray?, empty: String): String? {
            sb.appendLine("━━ $title ━━")
            if (data == null || data.isEmpty()) { sb.appendLine(empty); sb.appendLine(); return null }
            return try {
                val o = DecodeService.decodeBytes(data)
                sb.appendLine(o.text()); sb.appendLine()
                if (o.format == "bytes") null else o.fullJson
            } catch (e: Exception) { sb.appendLine("decode failed: ${e.javaClass.simpleName}: ${e.message}"); sb.appendLine(); null }
        }
        var rq: String? = null; var rs: String? = null; var up: String? = null; var down: String? = null
        if (!f.isTcp) {
            rq = section("REQUEST BODY", req, "(no request body)")
            rs = section("RESPONSE BODY", res, "(no response body)")
        }
        if (recs.isNotEmpty()) {
            up = section("STREAM ↑ app→server (all records joined)", TcpLog.reassemble(recs, true), "(nothing sent)")
            down = section("STREAM ↓ server→app (all records joined)", TcpLog.reassemble(recs, false), "(nothing received)")
            var shown = 0
            for ((i, r) in recs.withIndex()) {
                if (shown >= 40) { sb.appendLine("… per-record decode limited to the first 40 decodable records"); break }
                if (r.data.size < 16 || r.data.size > 65536) continue
                val o = try { DecodeService.decodeBytes(r.data) } catch (_: Exception) { continue }
                if (o.format == "bytes") continue
                shown++
                sb.appendLine("━━ RECORD #${i + 1} ${if (r.up) "↑" else "↓"} ${r.data.size} B ━━")
                sb.appendLine(o.text()); sb.appendLine()
            }
        }
        if (rq == null && rs == null && up == null && down == null)
            sb.appendLine("Nothing in this flow decoded into protobuf/JSON with the embedded AES key.")
        return Decoded(sb.toString(), rq, rs, up, down)
    }

    // ---------- copy / save menus ----------

    private class Item(val title: String, val action: () -> Unit)

    private fun popup(anchor: View, items: List<Item>) {
        val pm = PopupMenu(this, anchor)
        items.forEachIndexed { i, it -> pm.menu.add(0, i, i, it.title) }
        pm.setOnMenuItemClickListener { mi -> items[mi.itemId].action(); true }
        pm.show()
    }

    private fun bodyCopyItems(label: String, data: ByteArray?, ct: String, decodedJson: () -> Unit): List<Item> {
        if (data == null || data.isEmpty()) return emptyList()
        return listOf(
            Item("$label (text)") { ExportUi.copy(this, FlowText.bodyText(data, ct) ?: FlowText.hex(data), label) },
            Item("$label (hex)") { ExportUi.copy(this, FlowText.hex(data), label) },
            Item("$label (base64)") { ExportUi.copy(this, FlowText.base64(data), label) },
            Item("$label → decoded JSON") { decodedJson() }
        )
    }

    private fun showCopyMenu(anchor: View) {
        val f = flow ?: return
        val items = ArrayList<Item>()
        items += Item("URL") { ExportUi.copy(this, f.url, "url") }
        if (!f.isTcp) {
            items += Item("cURL") { b.btnCurl.performClick() }
            items += bodyCopyItems("Request body", req, f.reqHeader("Content-Type") ?: "") { ensureDecoded { d -> copyDecoded(d.reqJson) } }
            items += bodyCopyItems("Response body", res, f.resHeader("Content-Type") ?: "") { ensureDecoded { d -> copyDecoded(d.resJson) } }
        }
        if (recs.isNotEmpty()) {
            val up = TcpLog.reassemble(recs, true); val down = TcpLog.reassemble(recs, false)
            items += Item("Stream transcript") { ExportUi.copy(this, FlowText.transcript(recs, f.startedAt, 1 shl 20, Int.MAX_VALUE), "stream") }
            if (up.isNotEmpty()) {
                items += Item("Sent ↑ bytes (hex)") { ExportUi.copy(this, FlowText.hex(up), "up") }
                items += Item("Sent ↑ bytes (base64)") { ExportUi.copy(this, FlowText.base64(up), "up") }
                items += Item("Sent ↑ → decoded JSON") { ensureDecoded { d -> copyDecoded(d.upJson) } }
            }
            if (down.isNotEmpty()) {
                items += Item("Received ↓ bytes (hex)") { ExportUi.copy(this, FlowText.hex(down), "down") }
                items += Item("Received ↓ bytes (base64)") { ExportUi.copy(this, FlowText.base64(down), "down") }
                items += Item("Received ↓ → decoded JSON") { ensureDecoded { d -> copyDecoded(d.downJson) } }
            }
        }
        items += Item("Decoded output (all)") { ensureDecoded { d -> ExportUi.copy(this, d.text, "decoded") } }
        items += Item("Whole flow (text report)") { ExportUi.copy(this, FlowText.report(f, req, res, recs), "flow") }
        popup(anchor, items)
    }

    private fun copyDecoded(json: String?) {
        if (json == null) ExportUi.toast(this, "This part did not decode into protobuf/JSON") else ExportUi.copy(this, json, "decoded")
    }

    private fun showSaveMenu(anchor: View) {
        val f = flow ?: return
        val items = ArrayList<Item>()
        if (!f.isTcp) {
            req?.takeIf { it.isNotEmpty() }?.let { d -> items += Item("Request body") { saveBytes("flow-${f.id}.req.${FlowText.ext(f.reqHeader("Content-Type") ?: "", d)}", d) } }
            res?.takeIf { it.isNotEmpty() }?.let { d ->
                items += Item("Response body") { saveBytes("flow-${f.id}.res.${FlowText.ext(f.resHeader("Content-Type") ?: "", d)}", d) }
                items += Item("Share response body…") { shareBody(f, d) }
            }
        }
        if (recs.isNotEmpty()) {
            items += Item("Stream transcript (.txt)") { saveBytes("flow-${f.id}.stream.txt", FlowText.transcript(recs, f.startedAt, 1 shl 20, Int.MAX_VALUE).toByteArray()) }
            TcpLog.reassemble(recs, true).takeIf { it.isNotEmpty() }?.let { d -> items += Item("Sent ↑ bytes (.bin)") { saveBytes("flow-${f.id}.up.bin", d) } }
            TcpLog.reassemble(recs, false).takeIf { it.isNotEmpty() }?.let { d -> items += Item("Received ↓ bytes (.bin)") { saveBytes("flow-${f.id}.down.bin", d) } }
        }
        items += Item("Decoded output (.txt)") { ensureDecoded { d -> saveBytes("flow-${f.id}.decoded.txt", d.text.toByteArray()) } }
        items += Item("Decoded JSON files") {
            ensureDecoded { d ->
                val parts = listOf("req" to d.reqJson, "res" to d.resJson, "up" to d.upJson, "down" to d.downJson).filter { it.second != null }
                if (parts.isEmpty()) ExportUi.toast(this, "Nothing decoded into protobuf/JSON")
                else parts.forEach { (n, j) -> saveBytes("flow-${f.id}.$n.decoded.json", j!!.toByteArray()) }
            }
        }
        items += Item("Whole flow (.txt)") { saveBytes("flow-${f.id}.txt", FlowText.report(f, req, res, recs).toByteArray()) }
        popup(anchor, items)
    }

    private fun saveBytes(name: String, data: ByteArray) {
        val sid = FlowStore.current?.id ?: "session"
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                if (!ExportDir.canWriteDirect() && !Root.isGranted()) null
                else ExportDir.save(applicationContext, "bodies/$sid/$name", data)
            }
            when {
                r == null -> { ExportUi.toast(this@FlowDetailActivity, "Storage access needed for ${ExportDir.ROOT_PATH}", true); ExportDir.requestAccess(this@FlowDetailActivity) }
                r.isSuccess -> ExportUi.toast(this@FlowDetailActivity, "Saved ${r.getOrNull()?.absolutePath}", true)
                else -> ExportUi.toast(this@FlowDetailActivity, "Save failed: ${r.exceptionOrNull()?.message}", true)
            }
        }
    }

    private fun shareBody(f: Flow, data: ByteArray) {
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                File(cacheDir, "exports/body-${f.id}.${FlowText.ext(f.resHeader("Content-Type") ?: "", data)}").also { it.parentFile?.mkdirs(); it.writeBytes(data) }
            }
            val uri = FileProvider.getUriForFile(this@FlowDetailActivity, "$packageName.files", out)
            startActivity(Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share body"))
        }
    }
}
