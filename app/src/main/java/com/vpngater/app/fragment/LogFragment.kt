package vn.unlimit.vpngate.fragment

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.toColorInt
import androidx.fragment.app.Fragment
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.utils.AppLogger

class LogFragment : Fragment() {

    private var txtLogCount: TextView? = null
    private var txtLogContent: TextView? = null

    private val logListener: () -> Unit = {
        activity?.runOnUiThread {
            renderLogs()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.fragment_log, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        txtLogCount = view.findViewById(R.id.txt_log_count)
        txtLogContent = view.findViewById(R.id.txt_log_content)

        view.findViewById<Button>(R.id.btn_copy_log).setOnClickListener {
            val text = AppLogger.getAllAsText()
            if (text.isEmpty()) {
                Toast.makeText(context, "Log masih kosong", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("VPNGATEr Log", text))
            Toast.makeText(context, "Log disalin ke clipboard", Toast.LENGTH_SHORT).show()
        }

        view.findViewById<Button>(R.id.btn_clear_log).setOnClickListener {
            AppLogger.clear()
            Toast.makeText(context, "Log dibersihkan", Toast.LENGTH_SHORT).show()
        }

        renderLogs()
    }

    override fun onResume() {
        super.onResume()
        AppLogger.addListener(logListener)
        renderLogs()
    }

    override fun onPause() {
        super.onPause()
        AppLogger.removeListener(logListener)
    }

    private fun renderLogs() {
        val entries = AppLogger.getAll()
        txtLogCount?.text = "${entries.size} entri log"
        if (entries.isEmpty()) {
            txtLogContent?.text = "Belum ada log aktivitas."
            return
        }

        val sb = SpannableStringBuilder()
        entries.forEachIndexed { index, entry ->
            val line = entry.toPlainText()
            val start = sb.length
            sb.append(line)
            val color = when (entry.level) {
                AppLogger.Level.SUCCESS -> "#10B981".toColorInt()
                AppLogger.Level.WARN -> "#F59E0B".toColorInt()
                AppLogger.Level.ERROR -> "#EF4444".toColorInt()
                AppLogger.Level.INFO -> "#CBD5E1".toColorInt()
            }
            sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (index < entries.lastIndex) {
                sb.append("\n")
            }
        }
        txtLogContent?.text = sb
    }
}