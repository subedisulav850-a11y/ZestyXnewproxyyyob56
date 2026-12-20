// Kotlin, Android 8+, original destination of a REDIRECTed connection via conntrack (needs root + nf_conntrack)
package com.zesty.capture.core

import java.net.Socket

object OrigDst {
    class Dst(val ip: String, val port: Int)

    /**
     * iptables REDIRECT hides the real destination from the accepted socket and Java has no SO_ORIGINAL_DST,
     * so the entry is read from /proc/net/nf_conntrack (or ip_conntrack) by the client's source port.
     * Returns null when the kernel exposes neither file or no entry matches.
     * UNVERIFIED on real devices: depends on the kernel shipping nf_conntrack procfs.
     */
    fun resolve(client: Socket): Dst? {
        val sport = client.port
        if (sport <= 0) return null
        val r = Root.exec(
            "grep -h ' tcp ' /proc/net/nf_conntrack /proc/net/ip_conntrack 2>/dev/null | grep ' sport=$sport ' | head -n 6",
            timeoutSec = 8
        )
        if (r.output.isBlank()) return null
        var fallback: Dst? = null
        for (line in r.output.lines()) {
            val d = parseLine(line, sport) ?: continue
            if (line.contains("TIME_WAIT") || line.contains("CLOSE")) { if (fallback == null) fallback = d; continue }
            return d
        }
        return fallback
    }

    /** First src/dst/sport/dport group of a conntrack line is the original (pre-NAT) tuple. */
    fun parseLine(line: String, expectSport: Int): Dst? {
        var dst: String? = null; var sp = -1; var dp = -1
        for (t in line.trim().split(' ')) {
            when {
                t.startsWith("dst=") && dst == null -> dst = t.substring(4)
                t.startsWith("sport=") && sp < 0 -> sp = t.substring(6).toIntOrNull() ?: -1
                t.startsWith("dport=") && dp < 0 -> dp = t.substring(6).toIntOrNull() ?: -1
            }
        }
        if (dst == null || sp != expectSport || dp !in 1..65535) return null
        return Dst(dst, dp)
    }
}
