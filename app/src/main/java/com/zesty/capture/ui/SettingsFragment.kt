// Kotlin, Android 8+, root / CA / module / capture options
package com.zesty.capture.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.zesty.capture.BuildConfig
import com.zesty.capture.ZestyApp
import com.zesty.capture.core.ExportDir
import com.zesty.capture.core.ModuleInstaller
import com.zesty.capture.core.Prefs
import com.zesty.capture.core.Root
import com.zesty.capture.databinding.FragmentSettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SettingsFragment : Fragment() {
    private var _b: FragmentSettingsBinding? = null
    private val b get() = _b!!
    private val app get() = requireContext().applicationContext as ZestyApp

    override fun onCreateView(i: LayoutInflater, c: ViewGroup?, s: Bundle?): View {
        _b = FragmentSettingsBinding.inflate(i, c, false); return b.root
    }

    override fun onViewCreated(v: View, s: Bundle?) {
        b.tvAbout.text = "Zesty Capture Proxy ${BuildConfig.VERSION_NAME}\ncom.zesty.capture\nHTTP/1.x + HTTPS (MITM) + raw TCP capture for one app via root iptables redirect. Built-in AES/protobuf decoder."
        b.etPorts.setText(app.prefs.portsCsv)
        b.etMaxBody.setText(app.prefs.maxBodyMb.toString())
        b.swMitm.isChecked = app.prefs.mitm
        b.swQuic.isChecked = app.prefs.blockQuic
        b.swAllTcp.isChecked = app.prefs.allTcp
        b.swAutoExport.isChecked = app.prefs.autoExport
        b.swAllTcp.setOnCheckedChangeListener { _, on -> app.prefs.allTcp = on; toast(if (on) "Applies to the next capture. Needs conntrack to learn real destinations." else "Only the configured ports are redirected") }
        b.swAutoExport.setOnCheckedChangeListener { _, on -> app.prefs.autoExport = on }
        b.btnStorage.setOnClickListener { ExportDir.requestAccess(requireActivity()) }
        b.swMitm.setOnCheckedChangeListener { _, on -> app.prefs.mitm = on }
        b.swQuic.setOnCheckedChangeListener { _, on -> app.prefs.blockQuic = on }

        b.btnSavePorts.setOnClickListener {
            val p = Prefs.parsePorts(b.etPorts.text.toString())
            if (p.isEmpty()) toast("Enter ports between 1 and 45535, comma separated")
            else { app.prefs.portsCsv = p.joinToString(","); b.etPorts.setText(app.prefs.portsCsv); toast("Saved") }
        }
        b.btnSaveBody.setOnClickListener {
            val n = b.etMaxBody.text.toString().toIntOrNull()
            if (n == null) toast("Enter a number") else { app.prefs.maxBodyMb = n; toast("Saved: ${app.prefs.maxBodyMb} MB") }
        }
        b.btnRoot.setOnClickListener { refreshRoot(force = true) }
        b.btnCaRuntime.setOnClickListener { rootJob("Trusting CA…") { ModuleInstaller.installRuntime(requireContext(), app.ca) } }
        b.btnModuleInstall.setOnClickListener { rootJob("Installing module…") { ModuleInstaller.installModule(requireContext(), app.ca) } }
        b.btnModuleZip.setOnClickListener { exportFile("module") }
        b.btnCaExport.setOnClickListener { exportFile("crt") }
        b.btnModuleZip.text = "Export module .zip → ZestyXProxy/module"
        b.btnCaExport.text = "Export CA .crt → ZestyXProxy/module"
        b.btnCaUser.setOnClickListener {
            try { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) } catch (_: Exception) { toast("Open Settings > Security manually") }
        }
        refreshRoot(false)
        refreshCa()
        refreshStorage()
    }

    override fun onResume() {
        super.onResume()
        if (_b != null) refreshStorage()
    }

    private fun refreshStorage() {
        viewLifecycleOwner.lifecycleScope.launch {
            val direct = withContext(Dispatchers.IO) { ExportDir.canWriteDirect() }
            val perm = ExportDir.hasAccess(requireContext())
            if (_b == null) return@launch
            b.tvStorage.text = ExportDir.ROOT_PATH + "\n" + when {
                direct -> "writable"
                perm -> "permission granted, folder not creatable yet"
                else -> "no access (root copy will be used if superuser is granted)"
            }
            b.btnStorage.visibility = if (direct) View.GONE else View.VISIBLE
        }
    }

    private fun refreshRoot(force: Boolean) {
        b.tvRootStatus.text = "checking…"
        viewLifecycleOwner.lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { Root.isGranted(force) }
            if (_b == null) return@launch
            b.tvRootStatus.text = if (ok) "Superuser granted (uid 0)" else "Superuser NOT granted. Grant it in Magisk / KernelSU / APatch and re-check."
        }
    }

    private fun refreshCa() {
        viewLifecycleOwner.lifecycleScope.launch {
            val txt = withContext(Dispatchers.IO) {
                app.ca.init()
                val trusted = if (Root.isGranted()) ModuleInstaller.isTrustedNow(app.ca) else false
                val mod = if (Root.isGranted()) ModuleInstaller.isModuleInstalled() else false
                "subject hash: ${app.ca.subjectHashOld()}\nSHA-256: ${app.ca.sha256Fingerprint()}\n" +
                    "in system store now: ${if (trusted) "yes" else "no"}\nmodule installed: ${if (mod) "yes (reboot to load)" else "no"}"
            }
            if (_b != null) b.tvCaInfo.text = txt
        }
    }

    private fun rootJob(msg: String, job: () -> Root.Result) {
        toast(msg)
        viewLifecycleOwner.lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { if (!Root.isGranted()) Root.Result(-1, "Superuser not granted") else job() }
            if (_b == null) return@launch
            toast(if (r.ok) "Done" else "Failed (${r.code}): ${r.output.take(200)}")
            refreshCa()
        }
    }

    /** Builds the module zip / CA file, writes it to ZestyXProxy/module and offers to share it. */
    private fun exportFile(kind: String) {
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                app.ca.init()
                val cache = if (kind == "module") ModuleInstaller.buildZip(ctx, app.ca, File(ctx.cacheDir, "exports/ZestyCaptureProxy-module.zip"))
                else File(ctx.cacheDir, "exports/zesty-capture-ca.crt").also { it.parentFile?.mkdirs(); app.ca.crtFile().copyTo(it, true) }
                val saved = if (ExportDir.canWriteDirect() || Root.isGranted()) ExportDir.saveTree(cache, "module/${cache.name}") else null
                cache to saved
            }
            if (_b == null) return@launch
            val (cache, saved) = out
            val mime = if (kind == "module") "application/zip" else "application/x-x509-ca-cert"
            val ok = saved?.getOrNull()
            val msg = when {
                ok != null -> "Saved to ${ok.absolutePath}"
                saved == null -> "No storage access: grant it above, or share the file instead."
                else -> "Save failed: ${saved?.exceptionOrNull()?.message}"
            }
            androidx.appcompat.app.AlertDialog.Builder(requireContext()).setTitle("Export").setMessage(msg)
                .setPositiveButton("Share") { _, _ -> ExportUi.share(requireContext(), cache, mime) }
                .setNegativeButton("Close", null).show()
            if (saved == null) ExportDir.requestAccess(requireActivity())
        }
    }

    private fun toast(s: String) = Toast.makeText(requireContext(), s, Toast.LENGTH_LONG).show()

    override fun onDestroyView() { super.onDestroyView(); _b = null }
}
