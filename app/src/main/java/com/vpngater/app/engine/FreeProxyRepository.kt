package com.vpngater.app.engine

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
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
import org.json.JSONObject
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
    val city: String,
    val username: String = "",
    val password: String = ""
)

object FreeProxyRepository {
    const val PROXIFLY_JSON_URL =
        "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/all/data.json"

    private const val PREF_NAME = "vpngater_proxy_meta"
    private const val KEY_PROTO = "upstream_proxy_protocol"
    private const val KEY_COUNTRY = "upstream_proxy_country"
    private const val KEY_ANON = "upstream_proxy_anon"

    private val cachedByUrl = mutableMapOf<String, List<FreeProxyItem>>()
    private var lastLoadedUrl: String = PROXIFLY_JSON_URL

    private val URI_REGEX = Regex(
        """^(?:(http|https|socks4a?|socks5h?)://)?(?:([^:@\s]+)(?::([^@\s]*))?@)?(\[[^\]]+\]|[^:\s#/@]+):(\d{1,5})(?:[/?#].*)?$""",
        RegexOption.IGNORE_CASE
    )

    fun getCached(sourceUrl: String = lastLoadedUrl): List<FreeProxyItem> =
        cachedByUrl[sourceUrl].orEmpty()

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

    suspend fun fetchProxies(
        forceRefresh: Boolean = false,
        sourceUrl: String = PROXIFLY_JSON_URL
    ): List<FreeProxyItem> {
        val targetUrl = sourceUrl.ifBlank { PROXIFLY_JSON_URL }
        val existing = cachedByUrl[targetUrl]
        if (!forceRefresh && !existing.isNullOrEmpty()) {
            lastLoadedUrl = targetUrl
            return existing
        }
        return withContext(Dispatchers.IO) {
            val raw = downloadText(targetUrl)
            val parsed = parseProxiesAuto(raw, targetUrl)
            cachedByUrl[targetUrl] = parsed
            lastLoadedUrl = targetUrl
            parsed
        }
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

    /**
     * Parser terpadu yang mendukung:
     * 1. JSON array (Proxifly / Proxmint / array of objects)
     * 2. JSON object wrapper (Proxmint `{ "proxies": [...] }` / `{ "data": [...] }`)
     * 3. URI (`socks5://`, `socks4://`, `http://`, `https://`, optional `user:pass@`)
     * 4. Plain text (`IP:port` per baris)
     */
    fun parseProxiesAuto(raw: String, sourceUrl: String = ""): List<FreeProxyItem> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        return when {
            trimmed.startsWith("[") -> parseJsonArray(JSONArray(trimmed), sourceUrl)
            trimmed.startsWith("{") -> parseJsonObjectWrapper(trimmed, sourceUrl)
            else -> parsePlainTextOrUri(trimmed, sourceUrl)
        }
    }

    private fun inferDefaultProtocol(sourceUrl: String): String {
        val u = sourceUrl.lowercase()
        return when {
            "socks5" in u -> "socks5"
            "socks4" in u -> "socks4"
            "https" in u -> "https"
            else -> "http"
        }
    }

    private fun normalizeProtocol(rawProto: String, defaultProto: String): Pair<String, Boolean> {
        val p = rawProto.lowercase().trim()
        return when {
            p == "socks5h" || p == "socks5" -> "socks5" to false
            p == "socks4a" || p == "socks4" -> "socks4" to false
            p == "https" -> "http" to true
            p == "http" -> "http" to false
            else -> (if (defaultProto == "https") "http" else defaultProto) to (defaultProto == "https")
        }
    }

    private fun parseJsonObjectWrapper(raw: String, sourceUrl: String): List<FreeProxyItem> {
        val root = JSONObject(raw)
        val arr = root.optJSONArray("proxies")
            ?: root.optJSONArray("data")
            ?: root.optJSONArray("list")
            ?: root.optJSONArray("results")
            ?: return emptyList()
        return parseJsonArray(arr, sourceUrl)
    }

    private fun parseJsonArray(arr: JSONArray, sourceUrl: String): List<FreeProxyItem> {
        val defaultProto = inferDefaultProtocol(sourceUrl)
        val seen = LinkedHashSet<String>()
        val result = ArrayList<FreeProxyItem>(arr.length())

        for (i in 0 until arr.length()) {
            val itemObj = arr.optJSONObject(i)
            if (itemObj == null) {
                val strItem = arr.optString(i).trim()
                if (strItem.isNotEmpty()) {
                    parseSingleLine(strItem, defaultProto)?.let { parsed ->
                        if (seen.add(parsed.proxy)) result.add(parsed)
                    }
                }
                continue
            }

            val geo = itemObj.optJSONObject("geolocation") ?: itemObj.optJSONObject("geo")
            val rawProxyField = itemObj.optString("proxy", itemObj.optString("url", "")).trim()
            val ipField = itemObj.optString("ip", itemObj.optString("host", itemObj.optString("address", ""))).trim()
            val portField = itemObj.optInt("port", itemObj.optString("port", "0").toIntOrNull() ?: 0)
            val protoField = itemObj.optString(
                "protocol",
                itemObj.optString("type", itemObj.optString("scheme", defaultProto))
            ).trim()

            val (proto, inferredHttps) = normalizeProtocol(protoField, defaultProto)
            val isHttps = itemObj.optBoolean("https", itemObj.optBoolean("ssl", inferredHttps))
            val anonymity = itemObj.optString("anonymity", itemObj.optString("anon", "unknown"))
                .ifBlank { "unknown" }.lowercase()
            val score = itemObj.optInt("score", itemObj.optInt("quality", itemObj.optInt("speed", 50)))
            val country = (
                geo?.optString("country").orEmpty()
                    .ifBlank { itemObj.optString("country", itemObj.optString("country_code", "")) }
                ).ifBlank { "??" }.uppercase()
            val city = (
                geo?.optString("city").orEmpty()
                    .ifBlank { itemObj.optString("city", "") }
                ).ifBlank { "Unknown" }
            val user = itemObj.optString("username", itemObj.optString("user", "")).trim()
            val pass = itemObj.optString("password", itemObj.optString("pass", ""))

            val parsedFromUri = if (rawProxyField.isNotEmpty() && (ipField.isBlank() || portField <= 0)) {
                parseSingleLine(rawProxyField, defaultProto)
            } else null

            val finalIp = ipField.ifBlank { parsedFromUri?.ip.orEmpty() }
            val finalPort = if (portField in 1..65535) portField else (parsedFromUri?.port ?: 0)
            if (finalIp.isBlank() || finalPort !in 1..65535) continue

            val finalProto = if (protoField.isNotBlank()) proto else (parsedFromUri?.protocol ?: proto)
            val finalHttps = isHttps || (parsedFromUri?.https == true)
            val finalUser = user.ifBlank { parsedFromUri?.username.orEmpty() }
            val finalPass = pass.ifBlank { parsedFromUri?.password.orEmpty() }
            val key = "$finalProto://$finalIp:$finalPort"
            if (!seen.add(key)) continue

            result.add(
                FreeProxyItem(
                    proxy = key,
                    protocol = finalProto,
                    ip = finalIp,
                    port = finalPort,
                    https = finalHttps,
                    anonymity = anonymity,
                    score = score,
                    country = country,
                    city = city,
                    username = finalUser,
                    password = finalPass
                )
            )
        }
        return result.sortedByDescending { it.score }
    }

    private fun parsePlainTextOrUri(raw: String, sourceUrl: String): List<FreeProxyItem> {
        val defaultProto = inferDefaultProtocol(sourceUrl)
        val seen = LinkedHashSet<String>()
        val result = ArrayList<FreeProxyItem>()

        raw.lineSequence().forEach { line ->
            val cleaned = line.trim()
            if (cleaned.isEmpty() || cleaned.startsWith("#") || cleaned.startsWith("//")) return@forEach
            val firstToken = cleaned.substringBefore(' ').substringBefore('\t').trim()
            val parsed = parseSingleLine(firstToken, defaultProto) ?: return@forEach
            if (seen.add(parsed.proxy)) {
                result.add(parsed)
            }
        }
        return result
    }

    private fun parseSingleLine(token: String, defaultProto: String): FreeProxyItem? {
        val match = URI_REGEX.find(token.trim()) ?: return null
        val rawScheme = match.groupValues[1].lowercase().ifBlank { defaultProto }
        val (proto, isHttps) = normalizeProtocol(rawScheme, defaultProto)
        val user = match.groupValues[2]
        val pass = match.groupValues[3]
        val ip = match.groupValues[4].removePrefix("[").removeSuffix("]").trim()
        val port = match.groupValues[5].toIntOrNull() ?: return null
        if (ip.isBlank() || port !in 1..65535) return null

        val key = "$proto://$ip:$port"
        return FreeProxyItem(
            proxy = key,
            protocol = proto,
            ip = ip,
            port = port,
            https = isHttps,
            anonymity = "unknown",
            score = 50,
            country = "??",
            city = if (match.groupValues[1].isNotBlank()) "URI List" else "Plain List",
            username = user,
            password = pass
        )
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

        val proxySources = ServerSourcesRepository.getProxySources(context)
        var selectedSource = ServerSourcesRepository.getSelectedProxySource(context)
        var allItems: List<FreeProxyItem> = getCached(selectedSource.url)
        var protoFilter = "all"
        var anonFilter = "all"
        var onlyHttps = false

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(px(14), px(14), px(14), px(10))
        }

        val sourceSpinner = if (proxySources.size > 1) {
            Spinner(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(8) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * dp
                    setColor(Color.parseColor("#0F172A"))
                    setStroke(px(1), Color.parseColor("#1E293B"))
                }
                val labels = proxySources.map { "${it.name} [${it.type.uppercase()}]" }
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
                val initialIdx = proxySources.indexOfFirst { it.url == selectedSource.url }.coerceAtLeast(0)
                setSelection(initialIdx, false)
            }
        } else null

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

        val protoRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(8), 0, px(4))
        }
        val protoOptions = listOf("all" to "ALL", "http" to "HTTP", "socks4" to "SOCKS4", "socks5" to "SOCKS5")
        val protoViews = mutableMapOf<String, TextView>()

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
        val testResults = mutableMapOf<String, String>()
        val testingKeys = mutableSetOf<String>()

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
                val tvTest = TextView(context).apply {
                    id = 1004
                    text = "Test"
                    textSize = 10f
                    paint.isFakeBoldText = true
                    setTextColor(Color.parseColor("#38BDF8"))
                    setPadding(px(8), px(3), px(8), px(3))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 6f * dp
                        setColor(Color.parseColor("#16283D"))
                        setStroke(px(1), Color.parseColor("#38BDF8"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = px(6) }
                }
                topRow.addView(tvAddr)
                topRow.addView(tvProto)
                topRow.addView(tvTest)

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
                val tvTest = holder.itemView.findViewById<TextView>(1004)

                tvAddr.text = "${item.ip}:${item.port}"
                val protoLabel = if (item.https && item.protocol == "http") "HTTPS" else item.protocol.uppercase()
                tvProto.text = protoLabel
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
                val resultBadge = testResults[item.proxy]?.let { " • [$it]" }.orEmpty()
                tvMeta.text = "${item.country} (${item.city}) • ${item.anonymity} • Score ${item.score}$httpsBadge$resultBadge"

                val isTesting = testingKeys.contains(item.proxy)
                tvTest.text = if (isTesting) "..." else "Test"
                tvTest.isEnabled = !isTesting
                tvTest.setOnClickListener {
                    if (testingKeys.contains(item.proxy)) return@setOnClickListener
                    testingKeys.add(item.proxy)
                    tvTest.text = "..."
                    val pProto = ProxyProtocol.fromString(
                        if (item.https && item.protocol == "http") "https" else item.protocol
                    )
                    scope.launch {
                        val res = ProxyTunnelConnector.testProxy(
                            proxyHost = item.ip,
                            proxyPort = item.port,
                            protocol = pProto
                        )
                        testingKeys.remove(item.proxy)
                        testResults[item.proxy] = if (res.alive) "OK ${res.latencyMs}ms" else "DEAD"
                        val idx = shown.indexOfFirst { it.proxy == item.proxy }
                        if (idx >= 0) notifyItemChanged(idx)
                        Toast.makeText(
                            context,
                            "${item.ip}:${item.port} ($protoLabel): ${res.message}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                holder.itemView.setOnClickListener {
                    saveSelectedMeta(context, item)
                    EnginePrefs.setUpstreamProxy(
                        context,
                        true,
                        item.ip,
                        item.port,
                        item.username,
                        item.password
                    )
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
            txtStatus.text = "Mengunduh daftar proxy dari ${selectedSource.name}..."
            scope.launch {
                try {
                    val data = fetchProxies(forceRefresh = force, sourceUrl = selectedSource.url)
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

        sourceSpinner?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val pickedSource = proxySources.getOrNull(position) ?: return
                if (pickedSource.url != selectedSource.url) {
                    selectedSource = pickedSource
                    ServerSourcesRepository.setSelectedProxySource(context, pickedSource)
                    allItems = getCached(pickedSource.url)
                    if (allItems.isNotEmpty()) {
                        progress.visibility = View.GONE
                        applyFilter()
                    } else {
                        loadList(force = false)
                    }
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        if (sourceSpinner != null) {
            root.addView(sourceSpinner)
        }
        root.addView(edtSearch)
        root.addView(protoRow)
        root.addView(filterRow)
        root.addView(txtStatus)
        root.addView(progress)
        root.addView(recycler)

        dialogRef = AlertDialog.Builder(context)
            .setTitle("Daftar Proxy Siap Pakai (${selectedSource.name})")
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
            dialogRef?.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(Color.parseColor("#38BDF8"))
            dialogRef?.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.parseColor("#94A3B8"))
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