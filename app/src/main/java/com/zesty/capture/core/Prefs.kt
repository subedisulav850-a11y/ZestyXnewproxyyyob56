// Kotlin, Android 8+, app settings
package com.zesty.capture.core

import android.content.Context
import android.content.SharedPreferences

class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.applicationContext.getSharedPreferences("zesty_prefs", Context.MODE_PRIVATE)

    var selectedPkg: String
        get() = sp.getString("pkg", "") ?: ""
        set(v) = sp.edit().putString("pkg", v).apply()

    /** Original destination ports that get redirected. Each gets a local listener on 20000+port. */
    var portsCsv: String
        get() = sp.getString("ports", "80,443,8080,8443") ?: "80,443,8080,8443"
        set(v) = sp.edit().putString("ports", v).apply()

    var mitm: Boolean
        get() = sp.getBoolean("mitm", true)
        set(v) = sp.edit().putBoolean("mitm", v).apply()

    var blockQuic: Boolean
        get() = sp.getBoolean("quic", true)
        set(v) = sp.edit().putBoolean("quic", v).apply()

    var maxBodyMb: Int
        get() = sp.getInt("maxbody", 16)
        set(v) = sp.edit().putInt("maxbody", v.coerceIn(1, 256)).apply()

    /** Redirect every TCP port of the app (not only [portsCsv]) into one catch-all listener; destination comes from conntrack. */
    var allTcp: Boolean
        get() = sp.getBoolean("alltcp", false)
        set(v) = sp.edit().putBoolean("alltcp", v).apply()

    var autoExport: Boolean
        get() = sp.getBoolean("autoexport", false)
        set(v) = sp.edit().putBoolean("autoexport", v).apply()

    var askedStorage: Boolean
        get() = sp.getBoolean("askedstorage", false)
        set(v) = sp.edit().putBoolean("askedstorage", v).apply()

    var showSystemApps: Boolean
        get() = sp.getBoolean("sysapps", false)
        set(v) = sp.edit().putBoolean("sysapps", v).apply()

    fun ports(): List<Int> = parsePorts(portsCsv)

    companion object {
        const val LOCAL_BASE = 20000
        /** Catch-all listener for "all TCP ports" mode; below LOCAL_BASE so it never collides with 20000+port. */
        const val ALL_PORT = 19999
        fun parsePorts(csv: String): List<Int> =
            csv.split(',', ' ', ';').mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 1..(65535 - LOCAL_BASE) && it != 0 }.distinct()
        fun localPort(orig: Int) = LOCAL_BASE + orig
    }
}
