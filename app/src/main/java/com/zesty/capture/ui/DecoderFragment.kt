// Kotlin, Android 8+, Decoder tab: hex / base64 / file -> AES-CBC / inflate / protobuf JSON, saved to ZestyXProxy/decoded
package com.zesty.capture.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import com.zesty.capture.R
import com.zesty.capture.core.ExportDir
import com.zesty.capture.core.Root
import com.zesty.capture.databinding.FragmentDecoderBinding
import com.zesty.capture.decoder.DecodeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Survives tab switches (the fragment itself is recreated by the bottom navigation). */
class DecoderVm : ViewModel() {
    var input = ""
    var summary = ""
    var output = ""
    var fullJson: String? = null
    var loaded: ByteArray? = null
    var loadedMarker = ""
    var status = "ready"
    var ok = true
}

class DecoderFragment : Fragment() {
    private var _b: FragmentDecoderBinding? = null
    private val b get() = _b!!
    private val vm: DecoderVm by activityViewModels()
    private var busy = false
    private var programmatic = false

    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> if (uri != null) loadFile(uri) }

    override fun onCreateView(i: LayoutInflater, c: ViewGroup?, s: Bundle?): View {
        _b = FragmentDecoderBinding.inflate(i, c, false); return b.root
    }

    override fun onViewCreated(v: View, s: Bundle?) {
        setInput(vm.input)
        b.summaryBox.text = vm.summary
        b.outputBox.text = vm.output
        b.btnCopy.isEnabled = vm.fullJson != null
        b.btnSave.isEnabled = vm.fullJson != null
        setStatus(vm.status, vm.ok)

        b.inputBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b4: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                if (programmatic) return
                vm.input = e?.toString().orEmpty()
                if (vm.loaded != null && vm.input != vm.loadedMarker) vm.loaded = null
            }
        })
        b.btnPaste.setOnClickListener { paste() }
        b.btnClear.setOnClickListener { clearAll() }
        b.btnOpen.setOnClickListener { openDoc.launch(arrayOf("*/*")) }
        b.btnDecode.setOnClickListener { decode() }
        b.btnCopy.setOnClickListener { vm.fullJson?.let { ExportUi.copy(requireContext(), it, "zesty-decoded") } }
        b.btnSave.setOnClickListener { save() }
    }

    private fun setInput(t: String) {
        programmatic = true; b.inputBox.setText(t); programmatic = false
    }

    private fun setStatus(text: String, ok: Boolean = true) {
        vm.status = text; vm.ok = ok
        if (_b == null) return
        b.statusText.text = text
        b.statusDot.setTextColor(ContextCompat.getColor(requireContext(), if (ok) R.color.ok else R.color.danger))
    }

    private fun paste() {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(requireContext())?.toString()
        if (text.isNullOrBlank()) { setStatus("clipboard empty", false); return }
        vm.loaded = null; vm.input = text; setInput(text); setStatus("pasted")
    }

    private fun clearAll() {
        vm.input = ""; vm.summary = ""; vm.output = ""; vm.fullJson = null; vm.loaded = null
        setInput(""); b.summaryBox.text = ""; b.outputBox.text = ""
        b.btnCopy.isEnabled = false; b.btnSave.isEnabled = false
        setStatus("ready")
    }

    private fun loadFile(uri: Uri) {
        setStatus("reading file…")
        b.progress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                try {
                    val bytes = requireContext().contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@withContext Result.failure<ByteArray>(IllegalStateException("cannot open file"))
                    if (bytes.size > DecodeService.MAX_INPUT) Result.failure(IllegalStateException("file larger than 16 MB"))
                    else Result.success(bytes)
                } catch (e: Exception) { Result.failure(e) }
            }
            if (_b == null) return@launch
            b.progress.visibility = View.INVISIBLE
            r.fold(
                onSuccess = { bytes ->
                    val text = asPlainText(bytes)
                    if (text != null) { vm.loaded = null; vm.input = text; setInput(text) }
                    else {
                        val marker = "[binary file · ${bytes.size} bytes · decodes directly, edit this box to discard]"
                        vm.loaded = bytes; vm.loadedMarker = marker; vm.input = marker; setInput(marker)
                    }
                    setStatus("loaded ${bytes.size} B")
                },
                onFailure = { setStatus("open failed: ${it.message}", false) }
            )
        }
    }

    private fun asPlainText(b: ByteArray): String? {
        if (b.isEmpty() || b.size > 2 * 1024 * 1024) return null
        val s = try { String(b, Charsets.UTF_8) } catch (_: Exception) { return null }
        return if (s.any { it != '\t' && it != '\n' && it != '\r' && (it.isISOControl() || it == '\uFFFD') }) null else s
    }

    private fun decode() {
        if (busy) return
        val text = b.inputBox.text?.toString()?.trim().orEmpty()
        val bin = vm.loaded
        if (text.isEmpty() && bin == null) { setStatus("no input", false); return }
        busy = true
        b.btnDecode.isEnabled = false; b.btnDecode.text = "Decoding…"
        b.progress.visibility = View.VISIBLE
        setStatus("decoding…")
        viewLifecycleOwner.lifecycleScope.launch {
            val res = withContext(Dispatchers.Default) {
                try {
                    val o = if (bin != null && text == vm.loadedMarker) DecodeService.decodeBytes(bin) else DecodeService.decodeText(text)
                    Result.success(o)
                } catch (e: Exception) { Result.failure(e) }
            }
            busy = false
            if (_b == null) return@launch
            b.progress.visibility = View.INVISIBLE
            b.btnDecode.isEnabled = true; b.btnDecode.text = getString(R.string.decode)
            res.fold(
                onSuccess = { o ->
                    vm.summary = o.summary.joinToString("\n"); vm.output = o.json; vm.fullJson = o.fullJson
                    b.summaryBox.text = vm.summary; b.outputBox.text = vm.output
                    b.btnCopy.isEnabled = true; b.btnSave.isEnabled = true
                    val frames = o.doc.optJSONArray("frames")?.length() ?: 0
                    val bytes = o.doc.optJSONObject("source")?.optInt("bytes") ?: 0
                    setStatus("ok · ${o.format} · ${frames}f · ${bytes}B")
                },
                onFailure = { e ->
                    vm.summary = "${e.javaClass.simpleName}: ${e.message}"; vm.output = ""; vm.fullJson = null
                    b.summaryBox.text = vm.summary; b.outputBox.text = ""
                    b.btnCopy.isEnabled = false; b.btnSave.isEnabled = false
                    setStatus("failed", false)
                }
            )
        }
    }

    private fun save() {
        val json = vm.fullJson ?: return
        val name = "decoded/zesty_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.json"
        val ctx = requireContext().applicationContext
        b.progress.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                if (!ExportDir.canWriteDirect() && !Root.isGranted()) null
                else ExportDir.save(ctx, name, json.toByteArray(Charsets.UTF_8))
            }
            if (_b == null) return@launch
            b.progress.visibility = View.INVISIBLE
            when {
                r == null -> { ExportUi.toast(requireContext(), "Storage access needed for ${ExportDir.ROOT_PATH}", true); ExportDir.requestAccess(requireActivity()) }
                r.isSuccess -> { setStatus("saved"); ExportUi.toast(requireContext(), "Saved ${r.getOrNull()?.absolutePath}", true) }
                else -> { setStatus("save failed", false); ExportUi.toast(requireContext(), "Save failed: ${r.exceptionOrNull()?.message}", true) }
            }
        }
    }

    override fun onDestroyView() { super.onDestroyView(); _b = null }
}
