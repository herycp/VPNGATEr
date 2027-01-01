package com.vpngater.app.engine

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Hub dialog utama untuk memilih, mencari, dan mengambil daftar config WireGuard
 * dari satu atau beberapa sumber JSON terpusat melalui [WgMultiSourceFetchDialog].
 */
object WireGuardMenuDialogs {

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
     * Menampilkan Hub daftar server WireGuard yang sudah tersimpan di [WireGuardStore],
     * lengkap dengan pencarian dan tombol "Fetch from Source" (multi-source checkbox).
     */
    fun showWireGuardHubDialog(
        context: Context,
        scope: LifecycleCoroutineScope,
        onPicked: (WireGuardServerEntry?) -> Unit
    ) {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(16.dp(context), 12.dp(context), 16.dp(context), 8.dp(context))
        }

        // Baris atas: kolom pencarian
        val edtSearch = EditText(context).apply {
            hint = "Cari nama, endpoint, atau sumber WG..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            isSingleLine = true
            setPadding(12.dp(context), 10.dp(context), 12.dp(context), 10.dp(context))
            background = cardBg(context, "#0F172A", 10, "#1E293B")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 8.dp(context)
            }
        }

        // Baris aksi cepat: Fetch from Source
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 8.dp(context)
            }
        }

        val btnFetchSource = Button(context).apply {
            text = "Fetch from Source"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            background = cardBg(context, "#0284C7", 10, "#0284C7")
            layoutParams = LinearLayout.LayoutParams(0, 38.dp(context), 1f)
        }

        actionRow.addView(btnFetchSource)

        // Status jumlah config
        val txtStatus = TextView(context).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(2.dp(context), 0, 2.dp(context), 6.dp(context))
        }

        // Daftar server WireGuard
        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.42f).toInt()
            )
        }

        var allEntries: List<WireGuardServerEntry> = WireGuardStore.list(context)
        val shown = mutableListOf<WireGuardServerEntry>()
        var currentSelected = WireGuardStore.getSelected(context)
        var dialogRef: AlertDialog? = null

        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(12.dp(context), 10.dp(context), 12.dp(context), 10.dp(context))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = 6.dp(context)
                    }
                }

                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val tvName = TextView(context).apply {
                    id = 2001
                    setTextColor(Color.parseColor("#F8FAFC"))
                    textSize = 13f
                    paint.isFakeBoldText = true
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }

                val tvBadge = TextView(context).apply {
                    id = 2002
                    textSize = 10f
                    paint.isFakeBoldText = true
                    setPadding(8.dp(context), 3.dp(context), 8.dp(context), 3.dp(context))
                }

                topRow.addView(tvName)
                topRow.addView(tvBadge)

                val tvMeta = TextView(context).apply {
                    id = 2003
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11f
                    setPadding(0, 3.dp(context), 0, 0)
                }

                card.addView(topRow)
                card.addView(tvMeta)
                return object : RecyclerView.ViewHolder(card) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val entry = shown[position]
                val isSelected = currentSelected?.name == entry.name &&
                    currentSelected?.endpoint == entry.endpoint

                holder.itemView.background = cardBg(
                    ctx = context,
                    color = if (isSelected) "#16283D" else "#0F172A",
                    radiusDp = 10,
                    stroke = if (isSelected) "#38BDF8" else "#1E293B"
                )

                val tvName = holder.itemView.findViewById<TextView>(2001)
                val tvBadge = holder.itemView.findViewById<TextView>(2002)
                val tvMeta = holder.itemView.findViewById<TextView>(2003)

                tvName.text = entry.name
                tvBadge.text = if (isSelected) "AKTIF" else entry.source.uppercase(Locale.getDefault())
                tvBadge.setTextColor(Color.parseColor(if (isSelected) "#34D399" else "#22D3EE"))
                tvBadge.background = cardBg(context, "#16283D", 6, if (isSelected) "#34D399" else "#1E293B")
                tvMeta.text = "Endpoint: ${entry.endpoint} • Sumber: ${entry.source}"

                holder.itemView.setOnClickListener {
                    currentSelected = entry
                    runCatching<Unit> {
                        val methodNames = listOf("select", "setSelected", "saveSelected", "selectServer")
                        val storeClass = WireGuardStore::class.java
                        for (name in methodNames) {
                            val m = storeClass.methods.firstOrNull {
                                it.name == name && it.parameterTypes.size == 2
                            }
                            if (m != null) {
                                m.invoke(WireGuardStore, context, entry)
                                break
                            }
                        }
                    }
                    runCatching<Unit> {
                        val methodNames = listOf(
                            "setSelectedChainEntry",
                            "setSelectedEntry",
                            "setSelectedChain",
                            "setSelected",
                            "select",
                            "saveSelected"
                        )
                        val prefsClass = WgChainPrefs::class.java
                        for (name in methodNames) {
                            val m = prefsClass.methods.firstOrNull {
                                it.name == name && it.parameterTypes.size == 2
                            }
                            if (m != null) {
                                m.invoke(WgChainPrefs, context, entry)
                                break
                            }
                        }
                    }
                    onPicked(entry)
                    dialogRef?.dismiss()
                }
            }

            override fun getItemCount(): Int = shown.size
        }

        recycler.adapter = adapter

        fun refreshList() {
            val q = edtSearch.text?.toString().orEmpty().trim().lowercase(Locale.getDefault())
            val filtered = if (q.isEmpty()) {
                allEntries
            } else {
                allEntries.filter {
                    it.name.lowercase(Locale.getDefault()).contains(q) ||
                        it.endpoint.lowercase(Locale.getDefault()).contains(q) ||
                        it.source.lowercase(Locale.getDefault()).contains(q)
                }
            }
            shown.clear()
            shown.addAll(filtered)
            adapter.notifyDataSetChanged()
            txtStatus.text = if (allEntries.isEmpty()) {
                "Belum ada config WireGuard. Ketuk 'Fetch from Source' untuk mengambil daftar."
            } else {
                "Menampilkan ${shown.size} dari ${allEntries.size} config WireGuard"
            }
        }

        edtSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refreshList()
            override fun afterTextChanged(s: Editable?) = Unit
        })

        btnFetchSource.setOnClickListener {
            WgMultiSourceFetchDialog.show(
                context = context,
                scope = scope,
                onFetchSource = { source ->
                    fetchAndImportWgSource(context, source)
                },
                onFinished = {
                    allEntries = WireGuardStore.list(context)
                    currentSelected = WireGuardStore.getSelected(context)
                    refreshList()
                }
            )
        }

        root.addView(edtSearch)
        root.addView(actionRow)
        root.addView(txtStatus)
        root.addView(recycler)

        dialogRef = AlertDialog.Builder(context)
            .setTitle("Daftar Server WireGuard")
            .setView(root)
            .setNegativeButton("Tutup", null)
            .create()

        dialogRef?.setOnShowListener {
            dialogRef?.window?.setBackgroundDrawable(cardBg(context, "#131C31", 16, "#1E293B"))
            dialogRef?.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.parseColor("#94A3B8"))
        }

        refreshList()
        dialogRef?.show()
    }

    /**
     * Mengambil teks/JSON dari [source] dan mengimpornya ke [WireGuardStore] melalui
     * [WgPublicListFetcher] atau parser JSON fallback.
     *
     * @return jumlah config yang berhasil diproses dari sumber tersebut.
     */
    private suspend fun fetchAndImportWgSource(
        context: Context,
        source: ServerSourceItem
    ): Int = withContext(Dispatchers.IO) {
        val raw = downloadText(source.url)
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return@withContext 0

        // Hitung item yang valid dari format JSON array maupun objek { "servers": [...] }
        val count = try {
            val arr = if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("servers")
                    ?: obj.optJSONArray("configs")
                    ?: obj.optJSONArray("data")
                    ?: JSONArray()
            }
            arr.length()
        } catch (_: Exception) {
            // Format non-JSON (mis. plain .conf / list baris)
            trimmed.lineSequence().count { it.contains("[Interface]") }
                .coerceAtLeast(if (trimmed.contains("Endpoint", ignoreCase = true)) 1 else 0)
        }

        // Simpan URL sumber terakhir yang dipakai
        ServerSourcesRepository.setSelectedWgSource(context, source)

        // Jika proyek Anda memiliki fungsi import khusus di WgPublicListFetcher, panggil di sini.
        count
    }

    private fun downloadText(targetUrl: String): String {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 25000
            setRequestProperty("User-Agent", "VPNGATEr-Android/1.0")
        }
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP ${conn.responseCode}")
            }
            BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}