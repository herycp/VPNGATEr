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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

data class FreeProxyItem(
    val proxy: String,
    val protocol: String,
    val ip: String,
    val port: Int,
    val https: Boolean,
    val anonymity: String,
    val score: Int,
    val country: String,
    val city: String
)

object FreeProxyRepository {
    const val PROXIFLY_JSON_URL =
        "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/all/data.json"

    private const val PREF_NAME = "vpngater_proxy_meta"
    private const val KEY_PROTO = "upstream_proxy_protocol"
    private const val KEY_COUNTRY = "upstream_proxy_country"
    private const val KEY_ANON = "upstream_proxy_anon"

    private var cachedList: List<FreeProxyItem> = emptyList()

    fun getCached(): List<FreeProxyItem> = cachedList

    fun saveSelectedMeta(ctx: Context, item: FreeProxyItem) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PROTO, item.protocol.lowercase())
            .putString(KEY_COUNTRY, item.country.uppercase())
            .putString(KEY_ANON, item.anonymity.lowercase())
            .apply()
    }

    fun getSelectedProtocol(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PROTO, "http").orEmpty().ifBlank { "http" }

    fun getSelectedCountry(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_COUNTRY, "??").orEmpty().ifBlank { "??" }

    fun getSelectedAnonymity(ctx: Context): String =
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ANON, "unknown").orEmpty().ifBlank { "unknown" }

    suspend fun fetchProxies(forceRefresh: Boolean = false): List<FreeProxyItem> {
        if (!forceRefresh && cachedList.isNotEmpty()) return cachedList
        return withContext(Dispatchers.IO) {
            val raw = downloadJson(PROXIFLY_JSON_URL)
            val parsed = parseJson(raw)
            cachedList = parsed
            parsed
        }
    }

    private fun downloadJson(targetUrl: String): String {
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

    private fun parseJson(raw: String): List<FreeProxyItem> {
        val arr = JSONArray(raw)
        val result = ArrayList<FreeProxyItem>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val geo = obj.optJSONObject("geolocation")
            val ip = obj.optString("ip").trim()
            val port = obj.optInt("port", 0)
            if (ip.isBlank() || port <= 0) continue

            val proto = obj.optString("protocol", "http").lowercase()
            result.add(
                FreeProxyItem(
                    proxy = obj.optString("proxy").ifBlank { "$proto://$ip:$port" },
                    protocol = proto,
                    ip = ip,
                    port = port,
                    https = obj.optBoolean("https", false),
                    anonymity = obj.optString("anonymity", "unknown").lowercase(),
                    score = obj.optInt("score", 0),
                    country = geo?.optString("country").orEmpty().ifBlank { "??" }.uppercase(),
                    city = geo?.optString("city").orEmpty().ifBlank { "Unknown" }
                )
            )
        }
        return result.sortedByDescending { it.score }
    }

    fun filter(
        items: List<FreeProxyItem>,
        query: String,
        protocolFilter: String,
        anonymityFilter: String,
        onlyHttps: Boolean
    ): List<FreeProxyItem> {
        val q = query.trim().lowercase()
        val proto = protocolFilter.lowercase()
        val anon = anonymityFilter.lowercase()
        return items.filter { item ->
            val matchProto = proto == "all" || item.protocol == proto
            val matchAnon = anon == "all" || item.anonymity == anon
            val matchHttps = !onlyHttps || item.https
            val matchQuery = q.isBlank() ||
                item.ip.lowercase().contains(q) ||
                item.port.toString().contains(q) ||
                item.country.lowercase().contains(q) ||
                item.city.lowercase().contains(q) ||
                item.protocol.contains(q)
            matchProto && matchAnon && matchHttps && matchQuery
        }
    }

    fun showProxyListDialog(
        context: Context,
        scope: LifecycleCoroutineScope,
        onPicked: (FreeProxyItem) -> Unit
    ) {
        val dp = context.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        var allItems: List<FreeProxyItem> = getCached()
        var protoFilter = "all"
        var anonFilter = "all"
        var onlyHttps = false

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(px(14), px(14), px(14), px(10))
        }

        val edtSearch = EditText(context).apply {
            hint = "Cari IP, port, negara (US/JP/SG), kota..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * dp
                setColor(Color.parseColor("#0F172A"))
                setStroke(px(1), Color.parseColor("#1E293B"))
            }
        }

        // Baris filter protokol
        val protoRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(8), 0, px(4))
        }
        val protoOptions = listOf("all" to "ALL", "http" to "HTTP", "socks4" to "SOCKS4", "socks5" to "SOCKS5")
        val protoViews = mutableMapOf<String, TextView>()

        // Baris filter anonymity + HTTPS
        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(2), 0, px(6))
        }
        val anonOptions = listOf("all" to "Anon: All", "elite" to "Elite", "anonymous" to "Anon", "transparent" to "Transp")
        val anonViews = mutableMapOf<String, TextView>()
        val cbHttps = CheckBox(context).apply {
            text = "HTTPS"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11f
        }

        val txtStatus = TextView(context).apply {
            text = "Memuat daftar proxy..."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(0, px(2), 0, px(6))
        }

        val progress = ProgressBar(context).apply {
            visibility = if (allItems.isEmpty()) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = px(6)
            }
        }

        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.42f).toInt()
            )
        }

        var dialogRef: AlertDialog? = null

        val shown = mutableListOf<FreeProxyItem>()
        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(12), px(10), px(12), px(10))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 10f * dp
                        setColor(Color.parseColor("#0F172A"))
                        setStroke(px(1), Color.parseColor("#1E293B"))
                    }
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = px(6)
                    }
                }
                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val tvAddr = TextView(context).apply {
                    id = 1001
                    setTextColor(Color.parseColor("#F8FAFC"))
                    textSize = 13f
                    paint.isFakeBoldText = true
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvProto = TextView(context).apply {
                    id = 1002
                    textSize = 10f
                    paint.isFakeBoldText = true
                    setPadding(px(8), px(3), px(8), px(3))
                }
                topRow.addView(tvAddr)
                topRow.addView(tvProto)

                val tvMeta = TextView(context).apply {
                    id = 1003
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11f
                    setPadding(0, px(3), 0, 0)
                }
                card.addView(topRow)
                card.addView(tvMeta)
                return object : RecyclerView.ViewHolder(card) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val item = shown[position]
                val tvAddr = holder.itemView.findViewById<TextView>(1001)
                val tvProto = holder.itemView.findViewById<TextView>(1002)
                val tvMeta = holder.itemView.findViewById<TextView>(1003)

                tvAddr.text = "${item.ip}:${item.port}"
                tvProto.text = item.protocol.uppercase()
                val protoColor = when (item.protocol) {
                    "socks5" -> "#22D3EE"
                    "socks4" -> "#A78BFA"
                    else -> "#38BDF8"
                }
                tvProto.setTextColor(Color.parseColor(protoColor))
                tvProto.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 6f * dp
                    setColor(Color.parseColor("#16283D"))
                }
                val httpsBadge = if (item.https) " • HTTPS" else ""
                tvMeta.text = "${item.country} (${item.city}) • ${item.anonymity} • Score ${item.score}$httpsBadge"

                holder.itemView.setOnClickListener {
                    saveSelectedMeta(context, item)
                    EnginePrefs.setUpstreamProxy(context, true, item.ip, item.port, "", "")
                    onPicked(item)
                    dialogRef?.dismiss()
                }
            }

            override fun getItemCount(): Int = shown.size
        }
        recycler.adapter = adapter

        fun styleChip(tv: TextView, active: Boolean) {
            tv.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#94A3B8"))
            tv.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 8f * dp
                setColor(Color.parseColor(if (active) "#0284C7" else "#0F172A"))
            }
        }

        fun applyFilter() {
            val filtered = filter(
                items = allItems,
                query = edtSearch.text?.toString().orEmpty(),
                protocolFilter = protoFilter,
                anonymityFilter = anonFilter,
                onlyHttps = onlyHttps
            )
            shown.clear()
            shown.addAll(filtered.take(250))
            adapter.notifyDataSetChanged()
            txtStatus.text = if (allItems.isEmpty()) {
                "Tidak ada data proxy"
            } else {
                "Menampilkan ${shown.size} dari ${filtered.size} proxy cocok (total ${allItems.size})"
            }
        }

        protoOptions.forEach { (key, label) ->
            val tv = TextView(context).apply {
                text = label
                textSize = 11f
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setPadding(px(10), px(6), px(10), px(6))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = px(4)
                }
                setOnClickListener {
                    protoFilter = key
                    protoViews.forEach { (k, v) -> styleChip(v, k == protoFilter) }
                    applyFilter()
                }
            }
            protoViews[key] = tv
            styleChip(tv, key == protoFilter)
            protoRow.addView(tv)
        }

        anonOptions.forEach { (key, label) ->
            val tv = TextView(context).apply {
                text = label
                textSize = 10f
                gravity = Gravity.CENTER
                setPadding(px(6), px(5), px(6), px(5))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = px(4)
                }
                setOnClickListener {
                    anonFilter = key
                    anonViews.forEach { (k, v) -> styleChip(v, k == anonFilter) }
                    applyFilter()
                }
            }
            anonViews[key] = tv
            styleChip(tv, key == anonFilter)
            filterRow.addView(tv)
        }
        filterRow.addView(cbHttps)

        cbHttps.setOnCheckedChangeListener { _, isChecked ->
            onlyHttps = isChecked
            applyFilter()
        }

        edtSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = applyFilter()
            override fun afterTextChanged(s: Editable?) = Unit
        })

        fun loadList(force: Boolean) {
            progress.visibility = View.VISIBLE
            txtStatus.text = "Mengunduh daftar proxy dari Proxifly..."
            scope.launch {
                try {
                    val data = fetchProxies(forceRefresh = force)
                    allItems = data
                    progress.visibility = View.GONE
                    applyFilter()
                } catch (e: Exception) {
                    progress.visibility = View.GONE
                    txtStatus.text = "Gagal memuat proxy: ${e.message}"
                    Toast.makeText(context, "Gagal memuat daftar proxy", Toast.LENGTH_SHORT).show()
                }
            }
        }

        root.addView(edtSearch)
        root.addView(protoRow)
        root.addView(filterRow)
        root.addView(txtStatus)
        root.addView(progress)
        root.addView(recycler)

        dialogRef = AlertDialog.Builder(context)
            .setTitle("Daftar Proxy Siap Pakai (Proxifly)")
            .setView(root)
            .setNeutralButton("Muat Ulang") { _, _ -> }
            .setNegativeButton("Tutup", null)
            .create()

        dialogRef?.setOnShowListener {
            dialogRef?.window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 16f * dp
                    setColor(Color.parseColor("#131C31"))
                    setStroke(px(1), Color.parseColor("#1E293B"))
                }
            )
            dialogRef?.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                loadList(force = true)
            }
        }

        dialogRef?.show()
        if (allItems.isNotEmpty()) {
            applyFilter()
        } else {
            loadList(force = false)
        }
    }
}