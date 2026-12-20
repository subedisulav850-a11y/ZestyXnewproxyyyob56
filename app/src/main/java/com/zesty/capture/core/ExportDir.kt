// Kotlin, Android 8+, shared export folder /storage/emulated/0/ZestyXProxy (direct write, root-copy fallback)
package com.zesty.capture.core

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File

object ExportDir {
    const val ROOT_PATH = "/storage/emulated/0/ZestyXProxy"
    const val REQ_LEGACY_STORAGE = 4101

    val root: File get() = File(ROOT_PATH)

    fun hasAccess(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Opens the system screen (API 30+: "All files access") or the runtime prompt (API 26-29). */
    fun requestAccess(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 30) {
            val pkg = Uri.parse("package:${activity.packageName}")
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg))
            } catch (_: Exception) {
                try { activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {}
            }
        } else {
            ActivityCompat.requestPermissions(activity, arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_LEGACY_STORAGE)
        }
    }

    /** True only if a real file can be created in the export folder right now. */
    fun canWriteDirect(): Boolean = try {
        val d = root
        if (!d.isDirectory && !d.mkdirs()) false
        else {
            val probe = File(d, ".probe")
            probe.writeText("x"); probe.delete()
        }
    } catch (_: Exception) { false }

    fun dir(rel: String): File = File(root, rel)

    /** Writes [data] to ZestyXProxy/[rel]. Direct when allowed, otherwise staged and copied with root. */
    fun save(ctx: Context, rel: String, data: ByteArray): Result<File> {
        val dest = File(root, rel)
        try {
            dest.parentFile?.mkdirs()
            dest.writeBytes(data)
            return Result.success(dest)
        } catch (_: Exception) { /* fall back to root */ }
        val stage = File(ctx.cacheDir, "export_stage/${System.nanoTime()}").also { it.mkdirs() }
        return try {
            val f = File(stage, dest.name); f.writeBytes(data)
            copyWithRoot(f, dest)
        } finally { stage.deleteRecursively() }
    }

    /** Copies a file or a whole directory into ZestyXProxy/[rel]. */
    fun saveTree(src: File, rel: String): Result<File> {
        val dest = File(root, rel)
        try {
            dest.parentFile?.mkdirs()
            if (src.isDirectory) src.copyRecursively(dest, overwrite = true) else src.copyTo(dest, overwrite = true)
            return Result.success(dest)
        } catch (_: Exception) { /* fall back to root */ }
        return copyWithRoot(src, dest)
    }

    private fun copyWithRoot(src: File, dest: File): Result<File> {
        if (!Root.isGranted()) return Result.failure(IllegalStateException("No storage access and no root. Grant 'All files access' in Settings."))
        val s = Root.shQuote(src.absolutePath); val d = Root.shQuote(dest.absolutePath)
        val parent = Root.shQuote(dest.parentFile?.absolutePath ?: ROOT_PATH)
        val r = if (src.isDirectory)
            Root.exec("mkdir -p $parent", "rm -rf $d", "cp -r $s $d", "chmod -R a+rwX $d", timeoutSec = 120)
        else
            Root.exec("mkdir -p $parent", "cp -f $s $d", "chmod a+rw $d", timeoutSec = 60)
        return if (r.ok) Result.success(dest) else Result.failure(IllegalStateException("root copy failed (${r.code}): ${r.output.take(200)}"))
    }
}
