package com.vpngater.app.models

import android.content.Context
import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import android.util.Base64
import com.vpngater.app.App.Companion.instance
import com.vpngater.app.R
import com.vpngater.app.utils.DataUtil
import java.text.DecimalFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Created by dongh on 14/01/2018.
 */
class VPNGateConnection : Parcelable {
    // HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,logType,Operator,Message,OpenVPN_ConfigData_Base64
    var hostName: String? = null
    var ip: String? = null
    var score = 0
    var ping = 0
    var speed = 0
    var countryLong: String? = null
    var countryShort: String? = null
    var numVpnSession = 0
    var uptime = 0
    var totalUser = 0
    var totalTraffic: Long = 0
    var logType: String? = null
    var operator: String? = null
    var message: String? = null
    var openVpnConfigData: String? = null
    var tcpPort = 0
    var udpPort = 0
    private var isL2TPSupport = 0
    private var isSSTPSupport = 0
    var seTcpPort = 0
    var seUdpPort = 0

    /**
     * True jika metadata protokol (L2TP/SSTP/SoftEther) benar-benar berasal dari kolom CSV tambahan (>15 kolom),
     * bukan tebakan dari API resmi /api/iphone/ yang hanya berisi 15 kolom.
     */
    var hasExplicitProtocolMeta: Boolean = false

    val isUdpOnly: Boolean
        get() = seTcpPort <= 0 && seUdpPort > 0

    private constructor(`in`: Parcel) {
        hostName = `in`.readString()
        ip = `in`.readString()
        score = `in`.readInt()
        ping = `in`.readInt()
        speed = `in`.readInt()
        countryLong = `in`.readString()
        countryShort = `in`.readString()
        numVpnSession = `in`.readInt()
        uptime = `in`.readInt()
        totalUser = `in`.readInt()
        totalTraffic = `in`.readLong()
        logType = `in`.readString()
        operator = `in`.readString()
        message = `in`.readString()
        openVpnConfigData = `in`.readString()
        tcpPort = `in`.readInt()
        udpPort = `in`.readInt()
        isL2TPSupport = `in`.readInt()
        isSSTPSupport = `in`.readInt()
        seTcpPort = `in`.readInt()
        seUdpPort = `in`.readInt()
        hasExplicitProtocolMeta = `in`.readInt() == 1
    }

    // Empty constructor
    constructor()

    override fun writeToParcel(out: Parcel, flags: Int) {
        out.writeString(hostName)
        out.writeString(ip)
        out.writeInt(score)
        out.writeInt(ping)
        out.writeInt(speed)
        out.writeString(countryLong)
        out.writeString(countryShort)
        out.writeInt(numVpnSession)
        out.writeInt(uptime)
        out.writeInt(totalUser)
        out.writeLong(totalTraffic)
        out.writeString(logType)
        out.writeString(operator)
        out.writeString(message)
        out.writeString(openVpnConfigData)
        out.writeInt(tcpPort)
        out.writeInt(udpPort)
        out.writeInt(isL2TPSupport)
        out.writeInt(isSSTPSupport)
        out.writeInt(seTcpPort)
        out.writeInt(seUdpPort)
        out.writeInt(if (hasExplicitProtocolMeta) 1 else 0)
    }

    private fun decodeBase64(base64str: String): String? {
        return try {
            val plainBytes = Base64.decode(base64str.trim(), Base64.DEFAULT)
            String(plainBytes, Charsets.UTF_8)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    val calculateHostName: String
        get() {
            val name = hostName?.trim()?.trimEnd('.').orEmpty()
            if (name.isEmpty()) return ip.orEmpty()
            return if (name.endsWith(".opengw.net", ignoreCase = true)) name else "$name.opengw.net"
        }

    val scoreAsString: String
        get() = score.toString()

    val pingAsString: String
        get() = ping.toString()

    val numVpnSessionAsString: String
        get() = numVpnSession.toString()

    fun setOperatorString(operator: String) {
        this.operator = operator.replace("'s owner", "")
    }

    fun getOpenVpnConfigDataString(): String? {
        var openVpnConfigDataTmp = openVpnConfigData ?: return null
        val useDomain = instance?.dataUtil?.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false) == true
        val curIp = ip?.trim().orEmpty()
        if (useDomain && curIp.isNotEmpty() && calculateHostName.isNotEmpty()) {
            val remoteRegex = Regex("""(?m)^(remote\s+)${Regex.escape(curIp)}(\s+\d+.*)""")
            openVpnConfigDataTmp = remoteRegex.replace(openVpnConfigDataTmp) { m ->
                "${m.groupValues[1]}$calculateHostName${m.groupValues[2]}"
            }
        }
        return openVpnConfigDataTmp
    }

    fun setOpenVpnConfigDataString(openVpnConfigData: String) {
        this.openVpnConfigData = decodeBase64(openVpnConfigData)
        parseProtocolsFromOvpnConfig()
    }

    /**
     * Ekstrak protokol & port OpenVPN asli dari isi konfigurasi .ovpn tanpa memalsukan
     * seTcpPort=443, seUdpPort=443, atau isSSTPSupport=1.
     */
    private fun parseProtocolsFromOvpnConfig() {
        val config = openVpnConfigData ?: return
        var detectedProto = "tcp"
        var detectedPort = 0

        for (rawLine in config.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            val parts = line.split(Regex("""\s+"""))
            when (parts[0].lowercase(Locale.US)) {
                "proto" -> {
                    parts.getOrNull(1)?.lowercase(Locale.US)?.let { detectedProto = it }
                }
                "remote" -> {
                    detectedPort = parts.getOrNull(2)?.toIntOrNull() ?: detectedPort
                    parts.getOrNull(3)?.lowercase(Locale.US)?.let { remoteProto ->
                        if (remoteProto.startsWith("udp") || remoteProto.startsWith("tcp")) {
                            detectedProto = remoteProto
                        }
                    }
                }
            }
        }

        if (detectedPort > 0) {
            if (detectedProto.startsWith("udp")) {
                if (udpPort == 0) udpPort = detectedPort
            } else {
                if (tcpPort == 0) tcpPort = detectedPort
            }
        }
    }

    val openVpnConfigDataUdp: String?
        get() {
            var openVpnConfigDataUdp = openVpnConfigData ?: return null
            val curIp = ip?.trim().orEmpty()
            if (this.tcpPort > 0 && this.udpPort > 0) {
                openVpnConfigDataUdp = Regex("""(?m)^proto\s+tcp\S*""")
                    .replace(openVpnConfigDataUdp, "proto udp")
                if (curIp.isNotEmpty()) {
                    val remoteRegex = Regex("""(?m)^(remote\s+)${Regex.escape(curIp)}(\s+)$tcpPort\b""")
                    openVpnConfigDataUdp = remoteRegex.replace(openVpnConfigDataUdp) { m ->
                        "${m.groupValues[1]}$curIp${m.groupValues[2]}$udpPort"
                    }
                }
            }
            val useDomain = instance?.dataUtil?.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false) == true
            if (useDomain && curIp.isNotEmpty() && calculateHostName.isNotEmpty()) {
                val remoteRegex = Regex("""(?m)^(remote\s+)${Regex.escape(curIp)}(\s+\d+.*)""")
                openVpnConfigDataUdp = remoteRegex.replace(openVpnConfigDataUdp) { m ->
                    "${m.groupValues[1]}$calculateHostName${m.groupValues[2]}"
                }
            }
            return openVpnConfigDataUdp
        }

    val calculateSpeed: String
        get() = round(speed.toDouble() / (1000 * 1000))

    val calculateTotalTraffic: String
        get() {
            val inMB = totalTraffic.toDouble() / (1000 * 1000)
            if (inMB < 1000) {
                return round(inMB) + " MB"
            }
            val inGB = inMB / 1000
            if (inGB < 1000) {
                return round(inMB / 1000) + " GB"
            }
            return round(inGB / 1000) + " TB"
        }

    fun getCalculateUpTime(context: Context): String {
        if (uptime < 60000) {
            return round((uptime / 1000).toDouble()) + " " + context.resources.getString(R.string.seconds)
        }
        if (uptime < 3600000) {
            return (uptime.toDouble() / 60000).roundToInt()
                .toString() + " " + context.resources.getString(R.string.minutes)
        }
        if (uptime < 3600000 * 24) {
            return round(uptime.toDouble() / 3600000) + " " + context.resources.getString(R.string.hours)
        }
        return round(uptime.toDouble() / (24 * 3600000)) + " " + context.resources.getString(R.string.days)
    }

    private fun round(value: Double): String {
        val df = DecimalFormat("####0.###")
        return df.format(value)
    }

    override fun describeContents(): Int = 0

    fun toVPNGateItem(): VPNGateItem {
        return VPNGateItem(
            hostName = this.hostName.orEmpty(),
            ip = this.ip,
            score = this.score,
            ping = this.ping,
            speed = this.speed,
            countryLong = this.countryLong,
            countryShort = this.countryShort,
            numVpnSession = this.numVpnSession,
            uptime = this.uptime,
            totalUser = this.totalUser,
            totalTraffic = this.totalTraffic,
            logType = this.logType,
            operator = this.operator,
            message = this.message,
            openVpnConfigData = this.openVpnConfigData,
            tcpPort = this.tcpPort,
            udpPort = this.udpPort,
            // Simpan dukungan L2TP asli dari server agar tidak hilang di Android 13+ (dibutuhkan Built-in L2TP/IPsec)
            isL2TPSupport = this.isL2tpSupportedOnServer(),
            isSSTPSupport = this.isSSTPSupport(),
            seTcpPort = this.seTcpPort,
            seUdpPort = this.seUdpPort
        )
    }

    fun fromVPNGateItem(vpnGateItem: VPNGateItem): VPNGateConnection {
        hostName = vpnGateItem.hostName
        ip = vpnGateItem.ip
        score = vpnGateItem.score
        ping = vpnGateItem.ping
        speed = vpnGateItem.speed
        countryLong = vpnGateItem.countryLong
        countryShort = vpnGateItem.countryShort
        numVpnSession = vpnGateItem.numVpnSession
        uptime = vpnGateItem.uptime
        totalUser = vpnGateItem.totalUser
        totalTraffic = vpnGateItem.totalTraffic
        logType = vpnGateItem.logType
        operator = vpnGateItem.operator
        message = vpnGateItem.message
        openVpnConfigData = vpnGateItem.openVpnConfigData
        tcpPort = vpnGateItem.tcpPort
        udpPort = vpnGateItem.udpPort
        isL2TPSupport = if (vpnGateItem.isL2TPSupport) 1 else 0
        isSSTPSupport = if (vpnGateItem.isSSTPSupport) 1 else 0
        seTcpPort = vpnGateItem.seTcpPort
        seUdpPort = vpnGateItem.seUdpPort
        hasExplicitProtocolMeta = vpnGateItem.isSSTPSupport ||
            vpnGateItem.isL2TPSupport ||
            vpnGateItem.seTcpPort > 0 ||
            vpnGateItem.seUdpPort > 0
        parseProtocolsFromOvpnConfig()
        return this
    }

    val name: String
        get() = this.getName(false)

    fun getName(useUdp: Boolean, useSoftEther: Boolean = false): String {
        val useDomain = instance?.dataUtil?.getBooleanSetting(DataUtil.USE_DOMAIN_TO_CONNECT, false) == true
        val includeUdp = instance?.dataUtil?.getBooleanSetting(DataUtil.INCLUDE_UDP_SERVER, true) ?: true
        val address = if (useDomain) calculateHostName else ip.orEmpty()
        val label = countryLong?.takeIf { it.isNotBlank() } ?: address
        if (includeUdp) {
            val tcp = if (useSoftEther && seTcpPort > 0) seTcpPort else tcpPort
            val udp = if (useSoftEther && seUdpPort > 0) seUdpPort else udpPort
            if (tcp == 0 && udp == 0) {
                return String.format("%s[%s]", label, address)
            }
            val portStr = if (useUdp || tcp == 0) {
                "UDP:$udp"
            } else {
                "TCP:$tcp"
            }
            return String.format("%s[%s][%s]", label, address, portStr)
        }
        return String.format("%s[%s]", label, address)
    }

    /** Dukungan L2TP asli pada server (independen dari versi Android — dipakai Built-in L2TP/IPsec). */
    fun isL2tpSupportedOnServer(): Boolean = isL2TPSupport == 1

    /** Tetap kompatibel dengan panduan sistem L2TP bawaan Android (< Android 13). */
    fun isL2TPSupport(): Boolean {
        return isL2TPSupport == 1 && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
    }

    /** True hanya jika server terverifikasi mendukung MS-SSTP. */
    fun isSSTPSupport(): Boolean = isSSTPSupport == 1

    /** True jika server terverifikasi mendukung SSTP atau belum ada kolom metadata (API 15 kolom). */
    fun isSstpCandidate(): Boolean = isSSTPSupport == 1 || !hasExplicitProtocolMeta

    /** True jika server memiliki port SoftEther atau belum ada kolom metadata (API 15 kolom). */
    fun isSoftEtherCandidate(): Boolean = seTcpPort > 0 || seUdpPort > 0 || !hasExplicitProtocolMeta

    /** Port SSTP efektif (menggunakan seTcpPort asli bila tersedia, fallback 443 saat mencoba server 15 kolom). */
    fun effectiveSstpPort(): Int = if (seTcpPort > 0) seTcpPort else 443

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<VPNGateConnection> =
            object : Parcelable.Creator<VPNGateConnection> {
                override fun createFromParcel(`in`: Parcel): VPNGateConnection {
                    return VPNGateConnection(`in`)
                }

                override fun newArray(size: Int): Array<VPNGateConnection?> {
                    return arrayOfNulls(size)
                }
            }

        private fun String.toSafeInt(minValue: Long = 0L): Int =
            this.trim().toLongOrNull()?.coerceIn(minValue, Int.MAX_VALUE.toLong())?.toInt() ?: 0

        private fun String.toSafeLong(): Long =
            this.trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L

        fun fromCsv(csvLine: String): VPNGateConnection? {
            val cleanedLine = csvLine.trimEnd('\r', '\n')
            val properties = cleanedLine.split(",").dropLastWhile { it.isEmpty() }
            if (properties.size < 15) return null
            return try {
                val c = VPNGateConnection()
                c.hostName = properties[0].trim()
                c.ip = properties[1].trim()
                c.score = properties[2].toSafeInt()
                c.ping = properties[3].toSafeInt(minValue = -1L)
                c.speed = properties[4].toSafeInt()
                c.countryLong = properties[5].trim()
                c.countryShort = properties[6].trim()
                c.numVpnSession = properties[7].toSafeInt()
                c.uptime = properties[8].toSafeInt()
                c.totalUser = properties[9].toSafeInt()
                c.totalTraffic = properties[10].toSafeLong()
                c.logType = properties[11].trim()
                c.setOperatorString(properties[12].trim())
                c.message = properties[13].trim()

                val ovpnBase64 = properties[14]
                if (properties.size > 15) {
                    c.tcpPort = properties.getOrNull(15)?.trim()?.toIntOrNull() ?: 0
                    c.udpPort = properties.getOrNull(16)?.trim()?.toIntOrNull() ?: 0
                    c.isL2TPSupport = properties.getOrNull(17)?.trim()?.toIntOrNull() ?: 0
                    val sstpRaw = properties.getOrNull(18)?.trim()?.toIntOrNull()
                    if (sstpRaw != null) {
                        c.hasExplicitProtocolMeta = true
                        c.isSSTPSupport = sstpRaw
                    }
                    c.seTcpPort = properties.getOrNull(19)?.trim()?.toIntOrNull() ?: 0
                    c.seUdpPort = properties.getOrNull(20)?.trim()?.toIntOrNull() ?: 0
                } else {
                    c.hasExplicitProtocolMeta = false
                }

                c.setOpenVpnConfigDataString(ovpnBase64)
                c
            } catch (_: Exception) {
                null
            }
        }
    }
}