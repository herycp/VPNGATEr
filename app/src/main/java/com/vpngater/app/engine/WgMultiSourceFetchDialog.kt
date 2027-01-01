package com.vpngater.app.engine

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dialog "Fetch from Source" khusus WireGuard (WG) dengan checkbox multi-source
 * dan warna frame yang disamakan dengan tema aplikasi (#131C31 / #0F172A / #1E293B / #38BDF8).
 */
object WgMultiSourceFetchDialog {

    private fun Int.dp(ctx: Context): Int = (this * ctx.resources.displayMetrics.density).toInt()

    private fun cardBg(
        ctx: Context,
        color: String = "#131C31",
        radiusDp: Int = 16,
        stroke: String = "#1E293B"
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp.dp(ctx).toFloat()
            setColor(Color.parseColor(color))
            setStroke(1.dp(ctx), Color.parseColor(stroke))
        }
    }

    /**
     * Menampilkan daftar checkbox sumber WG dari [ServerSourcesRepository].
     * User dapat mencentang 1 atau lebih sumber lalu menekan "Fetch Terpilih".
     *
     * @param onFetchSource Dipanggil di IO thread untuk setiap sumber WG yang dicentang.
     *                      Kembalikan jumlah config yang berhasil ditambahkan/diperbarui.
     * @param onFinished Dipanggil di Main thread setelah semua sumber terpilih selesai di-fetch.
     */
    fun show(
        context: Context,
        scope: LifecycleCoroutineScope,
        onFetchSource: suspend (ServerSourceItem) -> Int,
        onFinished: (totalImported: Int) -> Unit
    ) {
        val sources = ServerSourcesRepository.getWgSources(context)
        if (sources.isEmpty()) {
            Toast.makeText(
                context,
                "Belum ada sumber WG di indeks JSON. Sinkronkan di menu Setting.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(16.dp(context), 12.dp(context), 16.dp(context), 8.dp(context))
        }

        val tvSubtitle = TextView(context).apply {
            text = "Pilih satu atau beberapa sumber WireGuard untuk di-fetch sekaligus:"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(2.dp(context), 0, 2.dp(context), 10.dp(context))
        }
        root.addView(tvSubtitle)

        val checkBoxes = mutableListOf<Pair<ServerSourceItem, CheckBox>>()
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val checkboxTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Color.parseColor("#38BDF8"), Color.parseColor("#64748B"))
        )

        sources.forEach { src ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12.dp(context), 10.dp(context), 12.dp(context), 10.dp(context))
                background = cardBg(context, "#0F172A", 12, "#1E293B")
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 8.dp(context)
                }
            }

            val cb = CheckBox(context).apply {
                isChecked = true
                buttonTintList = checkboxTint
            }

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = 8.dp(context)
                }
            }

            val tvName = TextView(context).apply {
                text = src.name
                textSize = 13f
                paint.isFakeBoldText = true
                setTextColor(Color.parseColor("#F8FAFC"))
            }

            val tvMeta = TextView(context).apply {
                text = "${src.type.uppercase()} • ${src.url}"
                textSize = 10.5f
                maxLines = 1
                setTextColor(Color.parseColor("#64748B"))
            }

            textCol.addView(tvName)
            textCol.addView(tvMeta)
            row.addView(cb)
            row.addView(textCol)
            row.setOnClickListener { cb.isChecked = !cb.isChecked }

            checkBoxes.add(src to cb)
            listContainer.addView(row)
        }

        val scroll = ScrollView(context).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.36f).toInt()
            )
        }

        val progress = ProgressBar(context).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = 8.dp(context)
            }
        }

        val tvStatus = TextView(context).apply {
            text = ""
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, 6.dp(context), 0, 2.dp(context))
        }

        root.addView(scroll)
        root.addView(progress)
        root.addView(tvStatus)

        val dlg = AlertDialog.Builder(context)
            .setTitle("Fetch from Source")
            .setView(root)
            .setPositiveButton("Fetch Terpilih", null)
            .setNeutralButton("Pilih Semua", null)
            .setNegativeButton("Batal", null)
            .create()

        dlg.setOnShowListener {
            dlg.window?.setBackgroundDrawable(cardBg(context, "#131C31", 16, "#1E293B"))
            val btnPos = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
            val btnNeu = dlg.getButton(AlertDialog.BUTTON_NEUTRAL)
            val btnNeg = dlg.getButton(AlertDialog.BUTTON_NEGATIVE)

            btnPos?.setTextColor(Color.parseColor("#38BDF8"))
            btnNeu?.setTextColor(Color.parseColor("#22D3EE"))
            btnNeg?.setTextColor(Color.parseColor("#94A3B8"))

            btnNeu?.setOnClickListener {
                val allChecked = checkBoxes.all { it.second.isChecked }
                checkBoxes.forEach { it.second.isChecked = !allChecked }
                btnNeu.text = if (allChecked) "Pilih Semua" else "Hapus Semua"
            }

            btnPos?.setOnClickListener {
                val selected = checkBoxes.filter { it.second.isChecked }.map { it.first }
                if (selected.isEmpty()) {
                    Toast.makeText(context, "Centang minimal 1 sumber WG", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                btnPos.isEnabled = false
                btnNeu?.isEnabled = false
                btnNeg?.isEnabled = false
                progress.visibility = View.VISIBLE
                tvStatus.setTextColor(Color.parseColor("#94A3B8"))

                scope.launch {
                    var totalImported = 0
                    var failedCount = 0
                    selected.forEachIndexed { idx, src ->
                        tvStatus.text = "Mengambil (${idx + 1}/${selected.size}): ${src.name}..."
                        try {
                            val count = withContext(Dispatchers.IO) { onFetchSource(src) }
                            totalImported += count
                        } catch (_: Exception) {
                            failedCount++
                        }
                    }
                    progress.visibility = View.GONE
                    dlg.dismiss()
                    val msg = if (failedCount > 0) {
                        "Selesai: $totalImported config WG ($failedCount sumber gagal)"
                    } else {
                        "Selesai: $totalImported config WG dari ${selected.size} sumber"
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    onFinished(totalImported)
                }
            }
        }

        dlg.show()
    }
}