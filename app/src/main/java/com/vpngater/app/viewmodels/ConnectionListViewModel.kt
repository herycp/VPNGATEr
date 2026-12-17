package com.vpngater.app.viewmodels

import android.app.Application
import android.util.Log
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.vpngater.app.App
import com.vpngater.app.models.VPNGateConnection
import com.vpngater.app.models.VPNGateConnectionList
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL

class ConnectionListViewModel(application: Application) : BaseViewModel(application) {
    companion object {
        const val TAG = "VPNGateViewModel"
        private const val PRIMARY_API_URL = "https://www.vpngate.net/api/iphone/"
        private const val FALLBACK_API_URL = "http://www.vpngate.net/api/iphone/"
    }

    var dataUtil: DataUtil = App.instance!!.dataUtil!!

    val vpnGateConnectionList = MutableLiveData<VPNGateConnectionList>()

    init {
        vpnGateConnectionList.value = dataUtil.connectionsCache
    }

    var isError: MutableLiveData<Boolean> = MutableLiveData(false)

    private fun getConnectionList(str: String?): VPNGateConnectionList {
        val list = VPNGateConnectionList()
        if (str.isNullOrBlank()) return list

        var br: BufferedReader? = null
        try {
            br = BufferedReader(StringReader(str))
            var line: String?
            while (br.readLine().also { line = it } != null) {
                val currentLine = line ?: continue
                if (currentLine.isNotBlank() && !currentLine.startsWith("*") && !currentLine.startsWith("#")) {
                    val connection = VPNGateConnection.fromCsv(currentLine)
                    if (connection != null) {
                        list.add(connection)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error when get connection list from csv", e)
            AppLogger.error("API", "Gagal parse CSV: ${e.message}")
        } finally {
            if (br != null) {
                try {
                    br.close()
                } catch (e: IOException) {
                    e.printStackTrace()
                }
            }
        }
        return list
    }

    private fun fetchCsvFromUrl(targetUrl: String): String {
        val url = URL(targetUrl)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("User-Agent", "VPNGATEr-Android/1.0")
        }
        return try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP $code dari $targetUrl")
            }
            BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                reader.readText()
            }
        } finally {
            conn.disconnect()
        }
    }

    fun getAPIData() {
        if (isLoading.value == true) {
            return
        }
        Log.d(TAG, "Start vpnItem from API")
        AppLogger.info("API", "Meminta daftar server dari $PRIMARY_API_URL")
        isLoading.postValue(true)
        isError.postValue(false)

        viewModelScope.launch {
            try {
                val csvString = withContext(Dispatchers.IO) {
                    try {
                        fetchCsvFromUrl(PRIMARY_API_URL)
                    } catch (primaryErr: Exception) {
                        AppLogger.warn("API", "HTTPS gagal (${primaryErr.message}), coba HTTP...")
                        fetchCsvFromUrl(FALLBACK_API_URL)
                    }
                }

                val connectionList = getConnectionList(csvString)
                if (connectionList.size() == 0) {
                    AppLogger.error("API", "Daftar server kosong (0 item ter-parse)")
                    isError.postValue(true)
                } else {
                    vpnGateConnectionList.value = connectionList
                    val itemsToInsert = connectionList.toVPNGateItems()
                    withContext(Dispatchers.IO) {
                        val dao = App.instance!!.vpnGateItemDao
                        dao.deleteAll()
                        dao.insertAll(*itemsToInsert.toTypedArray())
                        val itemCount = dao.count()
                        Log.i(TAG, "Total item: ${itemsToInsert.size}. Total in database: $itemCount")
                        AppLogger.success("API", "Berhasil memuat $itemCount server")
                        dataUtil.connectionsCache = connectionList
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Got exception when get connection list", e)
                AppLogger.error("API", "Gagal mengambil data server: ${e.message}")
                isError.postValue(true)
            } finally {
                isLoading.postValue(false)
            }
        }
    }
}