package com.vpngater.app.dialog

import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.vpngater.app.R
import com.vpngater.app.databinding.DialogServerListBinding
import com.vpngater.app.models.VPNGateConnection
import java.util.Locale

/**
 * Daftar server VPN Gate tersembunyi yang dipicu melalui tombol berwarna oranye di Dashboard.
 * Mendukung pencarian, panel filter lanjutan (Negara, Protokol, Ping maksimal),
 * pengurutan (Skor/Ping/Speed/Negara), dan refresh API.
 */
class ServerListBottomSheetDialog : BottomSheetDialogFragment() {

    interface Listener {
        fun onServerSelected(connection: VPNGateConnection)
        fun onRefreshRequested()
    }

    enum class SortMode { SCORE, PING, SPEED, COUNTRY }

    enum class ProtocolFilter(val label: String) {
        ALL("Protokol: Semua"),
        OPENVPN_TCP("OVPN TCP"),
        OPENVPN_UDP("OVPN UDP"),
        SOFTETHER("SoftEther"),
        SSTP("MS-SSTP"),
        L2TP("L2TP")
    }

    private var _binding: DialogServerListBinding? = null
    private val binding get() = _binding!!

    private var allServers: List<VPNGateConnection> = emptyList()
    private var selectedHost: String = ""
    private var initialQuery: String = ""
    private var listener: Listener? = null

    private var currentSortMode: SortMode = SortMode.SCORE
    private var currentCountryFilter: String = "ALL"
    private var currentProtocolFilter: ProtocolFilter = ProtocolFilter.ALL
    private var maxPingFilter: Int = Int.MAX_VALUE
    private var currentQuery: String = ""

    private lateinit var adapter: ServerAdapter

    fun setData(
        servers: List<VPNGateConnection>,
        selectedHostname: String,
        initialSearch: String = "",
        callback: Listener
    ) {
        allServers = servers
        selectedHost = selectedHostname
        initialQuery = initialSearch
        listener = callback
        if (_binding != null) {
            if (initialQuery.isNotEmpty()) {
                currentQuery = initialQuery
                binding.edtSearchServer.setText(initialQuery)
            }
            applyFilters()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(
            STYLE_NORMAL,
            com.google.android.material.R.style.Theme_Material3_DayNight_BottomSheetDialog
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogServerListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        val sheetDialog = dialog as? BottomSheetDialog ?: return
        val bottomSheet = sheetDialog.findViewById<FrameLayout>(
            com.google.android.material.R.id.design_bottom_sheet
        ) ?: return
        BottomSheetBehavior.from(bottomSheet).apply {
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
            peekHeight = (resources.displayMetrics.heightPixels * 0.85f).toInt()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = ServerAdapter(
            selectedHost = selectedHost,
            onClick = { conn ->
                listener?.onServerSelected(conn)
                dismiss()
            }
        )
        binding.rvServers.layoutManager = LinearLayoutManager(requireContext())
        binding.rvServers.adapter = adapter

        binding.btnCloseSheet.setOnClickListener { dismiss() }
        binding.btnRefreshServers.setOnClickListener {
            listener?.onRefreshRequested()
            dismiss()
        }

        if (initialQuery.isNotEmpty()) {
            currentQuery = initialQuery
            binding.edtSearchServer.setText(initialQuery)
        }

        binding.edtSearchServer.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentQuery = s?.toString().orEmpty().trim()
                applyFilters()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        // Toggle panel Filter Lanjutan (minimalis / collapsible)
        binding.btnToggleAdvancedFilter.setOnClickListener {
            val visible = binding.panelAdvancedFilter.visibility == View.VISIBLE
            binding.panelAdvancedFilter.visibility = if (visible) View.GONE else View.VISIBLE
            binding.btnToggleAdvancedFilter.text = if (visible) "Filter ▾" else "Filter ▴"
        }

        binding.btnCountryChip.setOnClickListener { cycleCountryFilter() }

        binding.btnProtocolFilter.setOnClickListener {
            val modes = ProtocolFilter.entries
            currentProtocolFilter = modes[(currentProtocolFilter.ordinal + 1) % modes.size]
            binding.btnProtocolFilter.text = currentProtocolFilter.label
            applyFilters()
        }

        binding.btnPingFilter.setOnClickListener {
            maxPingFilter = when (maxPingFilter) {
                Int.MAX_VALUE -> 50
                50 -> 100
                100 -> 200
                else -> Int.MAX_VALUE
            }
            binding.btnPingFilter.text = if (maxPingFilter == Int.MAX_VALUE) {
                "Ping: Semua"
            } else {
                "Ping ≤ ${maxPingFilter}ms"
            }
            applyFilters()
        }

        binding.btnResetFilters.setOnClickListener {
            currentCountryFilter = "ALL"
            currentProtocolFilter = ProtocolFilter.ALL
            maxPingFilter = Int.MAX_VALUE
            currentQuery = ""
            binding.edtSearchServer.setText("")
            binding.btnCountryChip.text = "Semua Negara"
            binding.btnProtocolFilter.text = ProtocolFilter.ALL.label
            binding.btnPingFilter.text = "Ping: Semua"
            applyFilters()
        }

        binding.chipSortScore.setOnClickListener { selectSort(SortMode.SCORE) }
        binding.chipSortPing.setOnClickListener { selectSort(SortMode.PING) }
        binding.chipSortSpeed.setOnClickListener { selectSort(SortMode.SPEED) }
        binding.chipSortCountry.setOnClickListener { selectSort(SortMode.COUNTRY) }

        updateSortChipHighlight()
        applyFilters()
    }

    private fun selectSort(mode: SortMode) {
        currentSortMode = mode
        updateSortChipHighlight()
        applyFilters()
    }

    private fun updateSortChipHighlight() {
        val activeBg = 0xFFEA580C.toInt()
        val inactiveBg = 0xFF1E293B.toInt()
        binding.chipSortScore.setBackgroundColor(if (currentSortMode == SortMode.SCORE) activeBg else inactiveBg)
        binding.chipSortPing.setBackgroundColor(if (currentSortMode == SortMode.PING) activeBg else inactiveBg)
        binding.chipSortSpeed.setBackgroundColor(if (currentSortMode == SortMode.SPEED) activeBg else inactiveBg)
        binding.chipSortCountry.setBackgroundColor(if (currentSortMode == SortMode.COUNTRY) activeBg else inactiveBg)
    }

    private fun cycleCountryFilter() {
        val countries = listOf("ALL") + allServers
            .mapNotNull { it.countryShort?.uppercase(Locale.US)?.takeIf { c -> c.isNotBlank() } }
            .distinct()
            .sorted()
        val idx = countries.indexOf(currentCountryFilter).let { if (it < 0) 0 else it }
        currentCountryFilter = countries[(idx + 1) % countries.size]
        binding.btnCountryChip.text = if (currentCountryFilter == "ALL") {
            "Semua Negara"
        } else {
            "Negara: $currentCountryFilter"
        }
        applyFilters()
    }

    private fun matchesProtocol(conn: VPNGateConnection): Boolean {
        return when (currentProtocolFilter) {
            ProtocolFilter.ALL -> true
            ProtocolFilter.OPENVPN_TCP -> conn.tcpPort > 0 || conn.openVpnConfigData != null
            ProtocolFilter.OPENVPN_UDP -> conn.udpPort > 0 || conn.openVpnConfigDataUdp != null
            ProtocolFilter.SOFTETHER -> true
            ProtocolFilter.SSTP -> true
            ProtocolFilter.L2TP -> conn.isL2TPSupport() && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
        }
    }

    private fun applyFilters() {
        val q = currentQuery.lowercase(Locale.getDefault())
        var filtered = allServers.filter { conn ->
            val matchCountry = currentCountryFilter == "ALL" ||
                conn.countryShort.orEmpty().equals(currentCountryFilter, ignoreCase = true)

            val matchProtocol = matchesProtocol(conn)

            val pingVal = parsePositivePing(conn.pingAsString)
            val matchPing = maxPingFilter == Int.MAX_VALUE || pingVal <= maxPingFilter

            val matchQuery = q.isEmpty() ||
                conn.calculateHostName.lowercase(Locale.getDefault()).contains(q) ||
                conn.ip.orEmpty().lowercase(Locale.getDefault()).contains(q) ||
                conn.countryLong.orEmpty().lowercase(Locale.getDefault()).contains(q) ||
                conn.operator.orEmpty().lowercase(Locale.getDefault()).contains(q)

            matchCountry && matchProtocol && matchPing && matchQuery
        }

        filtered = when (currentSortMode) {
            SortMode.SCORE -> filtered.sortedByDescending { parseNumericLong(it.scoreAsString) }
            SortMode.PING -> filtered.sortedBy { parsePositivePing(it.pingAsString) }
            SortMode.SPEED -> filtered.sortedByDescending { parseSpeedMbps(it.calculateSpeed) }
            SortMode.COUNTRY -> filtered.sortedBy { it.countryLong.orEmpty() }
        }

        binding.txtServerCount.text = "${filtered.size} server tersedia"
        binding.txtEmptyState.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        adapter.submitList(filtered, selectedHost)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class ServerAdapter(
        private var selectedHost: String,
        private val onClick: (VPNGateConnection) -> Unit
    ) : RecyclerView.Adapter<ServerAdapter.VH>() {

        private val data = mutableListOf<VPNGateConnection>()

        fun submitList(newData: List<VPNGateConnection>, activeHost: String) {
            selectedHost = activeHost
            data.clear()
            data.addAll(newData)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_server_compact, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(data[position], data[position].calculateHostName == selectedHost, onClick)
        }

        override fun getItemCount(): Int = data.size

        class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val txtFlag: TextView = itemView.findViewById(R.id.txtItemFlag)
            private val txtHost: TextView = itemView.findViewById(R.id.txtItemHost)
            private val txtMeta: TextView = itemView.findViewById(R.id.txtItemMeta)
            private val txtPing: TextView = itemView.findViewById(R.id.txtItemPing)
            private val txtProtocols: TextView = itemView.findViewById(R.id.txtItemProtocols)
            private val cardRoot: View = itemView.findViewById(R.id.cardServerItem)

            fun bind(conn: VPNGateConnection, isSelected: Boolean, onClick: (VPNGateConnection) -> Unit) {
                txtFlag.text = countryToFlag(conn.countryShort)
                txtHost.text = conn.calculateHostName
                txtMeta.text = "${conn.ip.orEmpty()} • ${conn.countryLong.orEmpty()} • ${conn.calculateSpeed}"
                txtPing.text = conn.pingAsString

                val badges = mutableListOf<String>()
                if (conn.openVpnConfigData != null || conn.tcpPort > 0 || conn.udpPort > 0) badges.add("OVPN")
                badges.add("SE")
                badges.add("SSTP")
                if (conn.isL2TPSupport() && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) badges.add("L2TP")
                txtProtocols.text = badges.joinToString(" • ")

                cardRoot.alpha = 1f
                txtHost.setTextColor(if (isSelected) 0xFFFB923C.toInt() else 0xFFF8FAFC.toInt())
                itemView.setOnClickListener { onClick(conn) }
            }
        }
    }

    companion object {
        const val TAG = "ServerListBottomSheetDialog"

        fun parseNumericLong(raw: String?): Long {
            val digits = raw.orEmpty().replace(",", "").replace(".", "")
                .filter { it.isDigit() }
            return digits.toLongOrNull() ?: 0L
        }

        fun parsePositivePing(raw: String?): Int {
            val num = raw.orEmpty().filter { it.isDigit() }.toIntOrNull()
            return if (num == null || num <= 0) 99999 else num
        }

        fun parseSpeedMbps(raw: String?): Double {
            val cleaned = raw.orEmpty().uppercase(Locale.US)
            val match = Regex("([0-9]+(?:\\.[0-9]+)?)").find(cleaned)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            return when {
                cleaned.contains("GBPS") -> match * 1000.0
                cleaned.contains("KBPS") -> match / 1000.0
                else -> match
            }
        }

        fun countryToFlag(rawCode: String?): String {
            val code = rawCode.orEmpty().trim().uppercase(Locale.US)
            if (code.length != 2 || !code.all { it in 'A'..'Z' }) return "🌐"
            val first = Character.codePointAt(code, 0) - 'A'.code + 0x1F1E6
            val second = Character.codePointAt(code, 1) - 'A'.code + 0x1F1E6
            return String(Character.toChars(first)) + String(Character.toChars(second))
        }
    }
}