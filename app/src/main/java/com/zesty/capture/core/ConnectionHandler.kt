// Kotlin, Android 8+, one redirected client connection: HTTP/1.x, TLS MITM, or raw TCP (plain or TLS-decrypted), logged as flows
package com.zesty.capture.core

import com.zesty.capture.model.Flow
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

class ProxyEnv(val ca: CaManager, val appPackage: String, val mitm: Boolean)

/** [origPort] is the original destination port, or 0 for the catch-all listener (looked up through conntrack). */
class ConnectionHandler(
    private val client: Socket,
    private val origPort: Int,
    private val env: ProxyEnv
) : Runnable {

    private class Upstream(val socket: Socket, val input: InputStream, val output: OutputStream) {
        fun close() { try { socket.close() } catch (_: Exception) {} }
    }

    private var dstPort = origPort
    private var dstIp = ""
    private var dstLookedUp = false

    /** Fills [dstIp] (and [dstPort] when it was unknown) from conntrack. Safe to call repeatedly. */
    private fun resolveDst(): Boolean {
        if (!dstLookedUp) {
            dstLookedUp = true
            OrigDst.resolve(client)?.let { dstIp = it.ip; if (dstPort == 0) dstPort = it.port }
        }
        return dstIp.isNotEmpty()
    }

    private fun portFor(scheme: String): Int =
        if (dstPort != 0) dstPort else if (scheme == "https" || scheme == "tls") 443 else 80

    override fun run() {
        try {
            client.tcpNoDelay = true
            if (origPort == 0) resolveDst()
            val rawIn = BufferedInputStream(client.getInputStream(), 16384)
            val rawOut = client.getOutputStream()
            val head = peek(rawIn, 700) ?: return
            when {
                head.isNotEmpty() && head[0] == 0x16.toByte() -> handleTls(rawIn, rawOut)
                looksHttp(head) -> serveHttp(rawIn, rawOut, "http", null, "", "")
                else -> rawTcp(rawIn, rawOut, "tcp", null, "", "", false)
            }
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    /**
     * Looks at the first bytes without consuming them. Returns an empty array when the client stays silent for
     * [timeoutMs] (server-speaks-first protocols), null on immediate EOF.
     */
    private fun peek(input: BufferedInputStream, timeoutMs: Int): ByteArray? {
        val buf = ByteArray(8); var got = 0
        input.mark(16)
        client.soTimeout = timeoutMs
        try {
            while (got < buf.size) {
                val r = input.read(buf, got, buf.size - got)
                if (r < 0) { if (got == 0) return null; break }
                got += r
                if (buf[0] == 0x16.toByte() || looksHttp(buf.copyOf(got))) break
            }
        } catch (_: SocketTimeoutException) {
        } finally {
            client.soTimeout = 0
            input.reset()
        }
        return buf.copyOf(got)
    }

    private fun looksHttp(p: ByteArray): Boolean {
        val sp = p.indexOf(' '.code.toByte())
        if (sp < 3) return false
        val tok = String(p, 0, sp, Charsets.US_ASCII)
        return tok in HTTP_METHODS
    }

    // ---------- TLS ----------

    private fun handleTls(rawIn: InputStream, rawOut: OutputStream) {
        val hello = ClientHello.read(rawIn)
        val sni = hello.sni
        if (sni == null) {
            // no hostname to forge a certificate for: relay the encrypted stream to the original address
            if (!resolveDst()) {
                failedFlow("https", "", "TLS connection without SNI and the original destination could not be resolved (conntrack unavailable)")
                return
            }
            passthrough(dstIp, hello.bytes, rawIn, rawOut, "TLS without SNI: encrypted tunnel to $dstIp, contents not visible")
            return
        }
        if (!env.mitm) { passthrough(sni, hello.bytes, rawIn, rawOut, "MITM off: encrypted tunnel, contents not visible"); return }

        val engine = env.ca.contextFor(sni).createSSLEngine().apply { useClientMode = false }
        val io = TlsEngineIo(engine, SequenceInputStream(ByteArrayInputStream(hello.bytes), rawIn), rawOut)
        try {
            io.handshake()
        } catch (e: Exception) {
            failedFlow("https", sni, "Client rejected our certificate or TLS failed (CA not in system store, or app pins): ${e.message}")
            return
        }
        try {
            val din = BufferedInputStream(io.input, 16384)
            val head = peek(din, 1500)
            when {
                head == null -> {}
                looksHttp(head) -> serveHttp(din, io.output, "https", sni, io.protocol, io.cipher)
                else -> rawTcp(din, io.output, "tls", sni, io.protocol, io.cipher, true)
            }
        } finally { io.close() }
    }

    private fun failedFlow(scheme: String, host: String, msg: String) {
        val f = FlowStore.newFlow()
        f.appPackage = env.appPackage; f.scheme = scheme; f.host = host; f.port = portFor(scheme)
        f.method = "TLS"; f.error = msg
        FlowStore.complete(f)
    }

    private fun passthrough(host: String, hello: ByteArray, rawIn: InputStream, rawOut: OutputStream, note: String) {
        val f = FlowStore.newFlow()
        f.appPackage = env.appPackage; f.scheme = "tunnel"; f.host = host; f.port = portFor("https"); f.method = "TLS"
        f.note = note
        var up: Upstream? = null
        try {
            up = connectUpstream(host, f.port, false)
            up.output.write(hello); up.output.flush()
            val (a, b) = tunnel(rawIn, rawOut, up, null, null, false)
            f.reqBodySize = a; f.resBodySize = b
        } catch (e: Exception) {
            f.error = "${e.javaClass.simpleName}: ${e.message}"
        } finally {
            up?.close(); FlowStore.complete(f)
        }
    }

    // ---------- raw TCP ----------

    /** Any stream that is not HTTP/1.x: relayed byte for byte and logged record by record (both directions). */
    private fun rawTcp(cin: InputStream, cout: OutputStream, scheme: String, sni: String?, tlsProto: String, tlsCipher: String, upstreamTls: Boolean) {
        val flow = FlowStore.newFlow()
        flow.kind = Flow.KIND_TCP
        flow.appPackage = env.appPackage; flow.scheme = scheme; flow.method = "TCP"
        flow.tlsProtocol = tlsProto; flow.tlsCipher = tlsCipher
        if (dstIp.isEmpty()) resolveDst()
        flow.dstIp = dstIp
        flow.host = sni ?: dstIp
        flow.port = portFor(scheme)
        FlowStore.touch()

        val log = FlowStore.openTcpLog(flow.id)
        var up: Upstream? = null
        try {
            val target = sni ?: dstIp.ifEmpty {
                throw EOFException("destination unknown: no conntrack entry (kernel without /proc/net/nf_conntrack?). Only SNI / Host-based traffic can be proxied on this device")
            }
            up = connectUpstream(target, flow.port, upstreamTls)
            flow.note = if (scheme == "tls") "TLS-decrypted raw stream" else "raw TCP stream"
            tunnel(cin, cout, up, log, flow, true)
        } catch (e: Exception) {
            if (flow.error.isEmpty()) flow.error = "${e.javaClass.simpleName}: ${e.message}"
        } finally {
            up?.close(); log.close()
            flow.reqBodySize = log.upTotal; flow.resBodySize = log.downTotal
            flow.reqTruncated = log.truncated; flow.resTruncated = log.truncated
            flow.msgCount = log.messages
            FlowStore.complete(flow)
        }
    }

    // ---------- HTTP/1.x ----------

    private fun hostOnly(h: String): String {
        val t = h.trim()
        return if (t.startsWith("[")) t.substringBefore(']').removePrefix("[") else t.substringBefore(':')
    }

    private fun statusOf(h: Http1.Head): Int = h.startLine.split(' ', limit = 3).getOrNull(1)?.toIntOrNull() ?: 0

    private fun serveHttp(cin: InputStream, cout: OutputStream, scheme: String, sniHost: String?, tlsProto: String, tlsCipher: String) {
        var up: Upstream? = null
        try {
            while (true) {
                val reqHead = Http1.readHead(cin) ?: break
                val parts = reqHead.startLine.split(' ', limit = 3)
                if (parts.size < 3 || parts[0] == "PRI") {
                    failedFlow(scheme, sniHost ?: "", if (parts[0] == "PRI") "HTTP/2 prior-knowledge (h2c) is not supported" else "Not HTTP/1.x traffic")
                    break
                }
                val method = parts[0]; val target = parts[1]; val version = parts[2]
                val flow = FlowStore.newFlow()
                flow.appPackage = env.appPackage; flow.scheme = scheme; flow.method = method; flow.target = target
                flow.httpVersion = version; flow.reqHeaders = reqHead.headers; flow.port = portFor(scheme)
                flow.tlsProtocol = tlsProto; flow.tlsCipher = tlsCipher
                flow.host = sniHost ?: reqHead.header("Host")?.let { hostOnly(it) } ?: ""
                flow.dstIp = dstIp
                FlowStore.touch()

                var reqSink: BodySink? = null
                var resSink: BodySink? = null
                var wsLog: TcpLogWriter? = null
                var keep = false
                try {
                    if (flow.host.isEmpty()) throw EOFException("no Host header and no SNI")
                    if (up == null) up = connectUpstream(flow.host, flow.port, scheme == "https")
                    val u = up!!

                    val (reqFr, reqLen) = Http1.requestFraming(reqHead)
                    u.output.write(reqHead.raw); u.output.flush()

                    var pending: Http1.Head? = null
                    var closeAfter = false
                    if (reqFr != Http1.Framing.NONE) {
                        if (reqHead.header("Expect")?.contains("100-continue", true) == true) {
                            val h = Http1.readHead(u.input) ?: throw EOFException("upstream closed")
                            val st = statusOf(h)
                            if (st in 100..199) { cout.write(h.raw); cout.flush() } else pending = h
                        }
                        if (pending == null) {
                            reqSink = FlowStore.openBodySink(flow.id, true)
                            closeAfter = Http1.pumpBody(reqFr, reqLen, cin, u.output, reqSink)
                            u.output.flush()
                        } else closeAfter = true
                    }

                    var resHeadOpt: Http1.Head? = null
                    while (resHeadOpt == null) {
                        val h = pending ?: Http1.readHead(u.input) ?: throw EOFException("upstream closed before response")
                        pending = null
                        val st = statusOf(h)
                        if (st in 100..199 && st != 101) { cout.write(h.raw); cout.flush() } else resHeadOpt = h
                    }
                    val resHead: Http1.Head = resHeadOpt
                    val status = statusOf(resHead)
                    flow.firstByteAt = System.currentTimeMillis()
                    flow.statusCode = status
                    flow.statusText = resHead.startLine.split(' ', limit = 3).getOrNull(2) ?: ""
                    flow.resHeaders = resHead.headers
                    if (flow.httpVersion.isEmpty()) flow.httpVersion = resHead.startLine.substringBefore(' ')
                    FlowStore.touch()

                    cout.write(resHead.raw); cout.flush()

                    if (status == 101) {
                        if (resHead.header("Upgrade")?.equals("websocket", true) == true)
                            flow.scheme = if (scheme == "https") "wss" else "ws"
                        wsLog = FlowStore.openTcpLog(flow.id)
                        flow.note = "Protocol switched (101). Raw frames are logged in the Stream tab."
                        val (a, b) = tunnel(cin, cout, u, wsLog, flow, false)
                        flow.note += " up ${BodyView.human(a)} / down ${BodyView.human(b)}"
                        keep = false
                    } else {
                        val (resFr, resLen) = Http1.responseFraming(method, status, resHead)
                        if (resFr != Http1.Framing.NONE) resSink = FlowStore.openBodySink(flow.id, false)
                        val untilClose = Http1.pumpBody(resFr, resLen, u.input, cout, resSink)
                        keep = !untilClose && !closeAfter &&
                            !reqHead.hasToken("Connection", "close") && !resHead.hasToken("Connection", "close") &&
                            !(version == "HTTP/1.0" && !reqHead.hasToken("Connection", "keep-alive"))
                    }
                } catch (e: Exception) {
                    if (flow.error.isEmpty()) flow.error = "${e.javaClass.simpleName}: ${e.message}"
                    keep = false
                } finally {
                    reqSink?.close(); resSink?.close(); wsLog?.close()
                    if (wsLog != null) {
                        flow.reqBodySize = wsLog.upTotal; flow.resBodySize = wsLog.downTotal
                        flow.reqTruncated = wsLog.truncated; flow.resTruncated = wsLog.truncated
                        flow.msgCount = wsLog.messages
                    } else {
                        flow.reqBodySize = reqSink?.total ?: 0; flow.reqTruncated = reqSink?.truncated ?: false
                        flow.resBodySize = resSink?.total ?: 0; flow.resTruncated = resSink?.truncated ?: false
                    }
                    FlowStore.complete(flow)
                }
                if (!keep) break
            }
        } finally { up?.close() }
    }

    // ---------- plumbing ----------

    private fun connectUpstream(host: String, port: Int, tls: Boolean): Upstream {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 15_000)
        s.tcpNoDelay = true
        if (!tls) return Upstream(s, BufferedInputStream(s.getInputStream(), 16384), s.getOutputStream())
        val ssl = SSLContext.getDefault().socketFactory.createSocket(s, host, port, true) as SSLSocket
        val p = ssl.sslParameters
        p.endpointIdentificationAlgorithm = "HTTPS"
        ssl.sslParameters = p
        ssl.startHandshake()
        return Upstream(ssl, BufferedInputStream(ssl.inputStream, 16384), ssl.outputStream)
    }

    /**
     * Bidirectional pipe until either side ends. Returns (client->upstream, upstream->client) byte counts.
     * With [log] every chunk is recorded; with [halfClose] a client EOF only shuts the upstream's write side so the
     * server can still finish its reply (TLS upstreams cannot half-close and are closed outright).
     */
    private fun tunnel(cin: InputStream, cout: OutputStream, up: Upstream, log: TcpLogWriter?, flow: Flow?, halfClose: Boolean): Pair<Long, Long> {
        val upBytes = java.util.concurrent.atomic.AtomicLong()
        val downBytes = java.util.concurrent.atomic.AtomicLong()
        val lastTouch = java.util.concurrent.atomic.AtomicLong()
        fun progress() {
            if (flow == null) return
            flow.reqBodySize = upBytes.get(); flow.resBodySize = downBytes.get()
            val now = System.currentTimeMillis()
            if (now - lastTouch.get() > 500) {
                lastTouch.set(now)
                if (log != null) flow.msgCount = log.messages
                FlowStore.touch()
            }
        }
        val t = Thread {
            try {
                val buf = ByteArray(16384)
                while (true) {
                    val r = cin.read(buf); if (r < 0) break
                    log?.write(true, buf, 0, r)
                    up.output.write(buf, 0, r); up.output.flush(); upBytes.addAndGet(r.toLong())
                    progress()
                }
            } catch (_: Exception) {
            } finally {
                if (halfClose) { try { up.socket.shutdownOutput() } catch (_: Exception) { up.close() } } else up.close()
            }
        }
        t.isDaemon = true; t.start()
        try {
            val buf = ByteArray(16384)
            while (true) {
                val r = up.input.read(buf); if (r < 0) break
                log?.write(false, buf, 0, r)
                cout.write(buf, 0, r); cout.flush(); downBytes.addAndGet(r.toLong())
                progress()
            }
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) {}
            up.close()
        }
        t.join(2000)
        return upBytes.get() to downBytes.get()
    }

    private companion object {
        val HTTP_METHODS = setOf("GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH", "CONNECT", "TRACE", "PRI")
    }
}
