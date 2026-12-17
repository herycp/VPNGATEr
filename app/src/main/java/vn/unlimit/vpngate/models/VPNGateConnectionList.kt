package vn.unlimit.vpngate.models

import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import androidx.sqlite.db.SimpleSQLiteQuery
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.db.VPNGateItemDao
import java.util.Locale

class VPNGateConnectionList : Parcelable {
    @JvmField
    var filter: Filter? = null
    var mKeyword: String? = null
    private var data: MutableList<VPNGateConnection>?
    private var vpnGateItemDao: VPNGateItemDao? = null
    private var sortField: String? = null
    private var sortType: Int? = null

    constructor() {
        data = ArrayList()
        vpnGateItemDao = App.instance!!.vpnGateItemDao
    }

    private constructor(`in`: Parcel) {
        data = `in`.createTypedArrayList(VPNGateConnection.CREATOR)
    }

    fun filter(inKeyword: String): VPNGateConnectionList {
        mKeyword = inKeyword
        val result = vpnGateItemDao!!.filterAndSort(buildQuery())
        clear()
        result.forEach { data!!.add(VPNGateConnection().fromVPNGateItem(it)) }
        return this
    }

    private fun getFilterQuery(): String {
        if (!mKeyword.isNullOrEmpty()) {
            val keyword = mKeyword!!.lowercase(Locale.getDefault()).replace("'", "''")
            return "LOWER(countryLong) LIKE '%$keyword%' OR LOWER(hostName) LIKE '%$keyword%' OR LOWER(operator) LIKE '%$keyword%' OR ip LIKE '%$keyword%'"
        }
        return ""
    }

    private fun getOrderQuery(): String {
        if (sortField.isNullOrEmpty()) {
            return ""
        }
        sortField = when (sortField) {
            "COUNTRY" -> SortProperty.COUNTRY
            "SPEED" -> SortProperty.SPEED
            "PING" -> SortProperty.PING
            "SCORE" -> SortProperty.SCORE
            "UPTIME" -> SortProperty.UPTIME
            "SESSION" -> SortProperty.SESSION
            else -> sortField
        }
        return if (sortType == ORDER.ASC) {
            " ORDER BY $sortField ASC"
        } else {
            " ORDER BY $sortField DESC"
        }
    }

    fun sort(property: String?, type: Int, skipProcessSort: Boolean = false) {
        sortField = property
        sortType = type
        if (skipProcessSort) {
            return
        }
        val sortedData: List<VPNGateItem>? = vpnGateItemDao?.filterAndSort(buildQuery())
        clear()
        sortedData?.forEach { data!!.add(VPNGateConnection().fromVPNGateItem(it)) }
    }

    fun add(vpnGateConnection: VPNGateConnection) {
        data!!.add(vpnGateConnection)
    }

    fun clear() {
        data!!.clear()
    }

    fun addAll(list: VPNGateConnectionList) {
        data!!.addAll(list.data!!)
    }

    fun get(index: Int): VPNGateConnection = data!![index]

    fun size(): Int = data!!.size

    fun advancedFilter(filter: Filter?): VPNGateConnectionList {
        this.filter = filter
        return advancedFilter()
    }

    private fun getOperator(numberFilterOperator: NumberFilterOperator): String {
        return when (numberFilterOperator) {
            NumberFilterOperator.EQUAL -> "="
            NumberFilterOperator.GREATER -> ">"
            NumberFilterOperator.GREATER_OR_EQUAL -> ">="
            NumberFilterOperator.LESS -> "<"
            NumberFilterOperator.LESS_OR_EQUAL -> "<="
        }
    }

    private fun appendQuery(currentQuery: String, queryToAppend: String): String {
        return if (currentQuery.isEmpty()) queryToAppend else "$currentQuery AND $queryToAppend"
    }

    private fun getWhereQuery(): String {
        var whereQuery = ""
        val activeFilter = filter ?: return ""

        // 1. Filter Negara
        if (!activeFilter.country.isNullOrBlank()) {
            val countryQuery = activeFilter.country!!
                .trim()
                .lowercase(Locale.getDefault())
                .replace("'", "''")
            whereQuery = appendQuery(
                whereQuery,
                "(LOWER(countryLong) LIKE '%$countryQuery%' OR LOWER(countryShort) = '$countryQuery')"
            )
        }

        // 2. Filter Ping
        if (activeFilter.ping != null) {
            whereQuery = appendQuery(
                whereQuery,
                "ping ${getOperator(activeFilter.pingFilterOperator)} ${activeFilter.ping}"
            )
        }

        // 3. Filter Speed (satuan Mbps -> bps)
        if (activeFilter.speed != null) {
            val speedInBps = activeFilter.speed!!.toLong() * 1000L * 1000L
            whereQuery = appendQuery(
                whereQuery,
                "speed ${getOperator(activeFilter.speedFilterOperator)} $speedInBps"
            )
        }

        // 4. Filter Session
        if (activeFilter.sessionCount != null) {
            whereQuery = appendQuery(
                whereQuery,
                "numVpnSession ${getOperator(activeFilter.sessionCountFilterOperator)} ${activeFilter.sessionCount}"
            )
        }

        // 5. Filter Protokol (Gunakan OR agar tidak saling mengunci!)
        val showL2tp = activeFilter.isShowL2TP && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
        val allProtocolsChecked = activeFilter.isShowTCP && activeFilter.isShowUDP && activeFilter.isShowSSTP &&
            (showL2tp || Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)

        if (!allProtocolsChecked) {
            val protocolConditions = mutableListOf<String>()
            if (activeFilter.isShowTCP) {
                protocolConditions.add("tcpPort > 0")
            }
            if (activeFilter.isShowUDP) {
                protocolConditions.add("udpPort > 0")
            }
            if (showL2tp) {
                protocolConditions.add("isL2TPSupport = 1")
            }
            if (activeFilter.isShowSSTP) {
                protocolConditions.add("isSSTPSupport = 1")
            }
            if (protocolConditions.isNotEmpty()) {
                whereQuery = appendQuery(
                    whereQuery,
                    "(${protocolConditions.joinToString(" OR ")})"
                )
            }
        }

        return whereQuery
    }

    private fun buildQuery(): SimpleSQLiteQuery {
        val selectQuery = "SELECT * FROM vpngateitem"
        var whereQuery = getWhereQuery()
        val filterQuery = getFilterQuery()
        if (filterQuery.isNotEmpty()) {
            whereQuery = if (whereQuery.isNotEmpty()) {
                appendQuery(whereQuery, "($filterQuery)")
            } else {
                filterQuery
            }
        }
        val orderQuery = getOrderQuery()
        return if (whereQuery.isNotEmpty()) {
            SimpleSQLiteQuery("$selectQuery WHERE $whereQuery$orderQuery")
        } else {
            SimpleSQLiteQuery("$selectQuery$orderQuery")
        }
    }

    fun advancedFilter(): VPNGateConnectionList {
        clear()
        val filteredResult: List<VPNGateItem>? = vpnGateItemDao?.filterAndSort(buildQuery())
        filteredResult?.forEach {
            data!!.add(VPNGateConnection().fromVPNGateItem(it))
        }
        return this
    }

    override fun describeContents(): Int = 0

    override fun writeToParcel(out: Parcel, flags: Int) {
        out.writeTypedList(data)
    }

    fun toVPNGateItems(): List<VPNGateItem> {
        return data?.map { it.toVPNGateItem() } ?: emptyList()
    }

    fun fromVPNGateItems(vpnGateItems: List<VPNGateItem>): VPNGateConnectionList {
        data?.clear()
        vpnGateItems.forEach { data?.add(VPNGateConnection().fromVPNGateItem(it)) }
        return this
    }

    enum class NumberFilterOperator {
        EQUAL,
        GREATER,
        GREATER_OR_EQUAL,
        LESS,
        LESS_OR_EQUAL
    }

    class Filter {
        var country: String? = null
        var isShowTCP: Boolean = true
        var isShowUDP: Boolean = true
        var isShowL2TP: Boolean = true
        var isShowSSTP: Boolean = true
        var ping: Int? = null
        var pingFilterOperator: NumberFilterOperator = NumberFilterOperator.LESS_OR_EQUAL
        var speed: Int? = null
        var speedFilterOperator: NumberFilterOperator = NumberFilterOperator.GREATER_OR_EQUAL
        var sessionCount: Int? = null
        var sessionCountFilterOperator: NumberFilterOperator = NumberFilterOperator.LESS_OR_EQUAL
    }

    object ORDER {
        const val ASC: Int = 0
        const val DESC: Int = 1
    }

    object SortProperty {
        const val COUNTRY: String = "countryShort"
        const val SPEED: String = "speed"
        const val PING: String = "ping"
        const val SCORE: String = "score"
        const val UPTIME: String = "uptime"
        const val SESSION: String = "numVpnSession"
    }

    companion object CREATOR : Parcelable.Creator<VPNGateConnectionList> {
        override fun createFromParcel(`in`: Parcel): VPNGateConnectionList =
            VPNGateConnectionList(`in`)

        override fun newArray(size: Int): Array<VPNGateConnectionList?> = arrayOfNulls(size)
    }
}