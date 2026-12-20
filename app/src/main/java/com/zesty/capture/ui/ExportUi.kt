// Kotlin, Android 8+, shared export / share helpers for the UI (progress, root fallback, result dialog)
package com.zesty.capture.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.zesty.capture.core.ExportDir
import com.zesty.capture.core.Root
import com.zesty.capture.core.SessionExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

object ExportUi {
    private const val CLIP_LIMIT = 900_000 // Binder transactions fail above ~1 MB

    /** Exports the session currently loaded in [com.zesty.capture.core.FlowStore]. [prepare] runs on IO first (e.g. open a saved session). */
    fun exportSession(activity: AppCompatActivity, progress: LinearProgressIndicator?, prepare: () -> Boolean = { true }) {
        activity.lifecycleScope.launch {
            val canWrite = withContext(Dispatchers.IO) { ExportDir.canWriteDirect() || Root.isGranted() }
            if (!canWrite) {
                toast(activity, "Storage access is needed to write ${ExportDir.ROOT_PATH}")
                ExportDir.requestAccess(activity); return@launch
            }
            progress?.apply { isIndeterminate = true; visibility = View.VISIBLE }
            val res = withContext(Dispatchers.IO) {
                try {
                    if (!prepare()) return@withContext Result.failure<SessionExporter.Result>(IllegalStateException("Cannot open this session while a capture is running"))
                    Result.success(SessionExporter.export(activity.applicationContext, true) { done, total, _ ->
                        activity.runOnUiThread { progress?.apply { isIndeterminate = false; max = total; setProgress(done) } }
                    })
                } catch (e: Exception) { Result.failure(e) }
            }
            progress?.visibility = View.INVISIBLE
            res.fold(
                onSuccess = { done(activity, it) },
                onFailure = { toast(activity, "Export failed: ${it.message}", long = true) }
            )
        }
    }

    private fun done(activity: AppCompatActivity, r: SessionExporter.Result) {
        val msg = buildString {
            appendLine("${r.flows} flows (${r.tcp} with TCP streams), ${r.decoded} decoded bodies.")
            appendLine()
            appendLine(r.dir.absolutePath)
            r.zip?.let { appendLine(it.absolutePath) }
            if (r.note.isNotEmpty()) { appendLine(); append(r.note) }
        }
        val b = AlertDialog.Builder(activity).setTitle("Session exported").setMessage(msg).setPositiveButton("OK", null)
        r.zip?.let { z -> b.setNeutralButton("Share zip") { _, _ -> share(activity, z, "application/zip") } }
        b.show()
    }

    fun share(ctx: Context, f: File, mime: String) {
        try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
            ctx.startActivity(Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share"))
        } catch (e: Exception) { toast(ctx, "Cannot share: ${e.message}") }
    }

    /** Clipboard copy that refuses payloads the system would reject. */
    fun copy(ctx: Context, text: String, label: String = "zesty") {
        if (text.length > CLIP_LIMIT) {
            toast(ctx, "Too large for the clipboard (${text.length / 1024} KB). Use Save instead.", long = true); return
        }
        try {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text))
            toast(ctx, "Copied")
        } catch (e: Exception) { toast(ctx, "Copy failed: ${e.message}") }
    }

    fun toast(ctx: Context, s: String, long: Boolean = false) =
        Toast.makeText(ctx, s, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
}
