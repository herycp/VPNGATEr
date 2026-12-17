package com.vpngater.app.viewmodels

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.vpngater.app.App
import com.vpngater.app.models.VPNGateConnection
import com.vpngater.app.models.VPNGateConnectionList
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

class ConnectionListViewModel(application: Application) : AndroidViewModel(application) {
    private val dataUtil: DataUtil = (application as App).dataUtil!!
    val vpnGateConnectionList: MutableLiveData<VPNGateConnectionList?> = MutableLiveData(null)
    val isLoading: MutableLiveData<Boolean> = MutableLiveData(false)
    val isError: MutableLiveData<Boolean> = MutableLiveData(false)

    private var isFetching = false

    fun getAPIData() {
        if (isFetching) {
            AppLogger.info("API", "Request sebelumnya masih berjalan, melewati duplikat...")
            return
        }
        isFetching = true
        isLoading.postValue(true)
        isError.postValue(false)

        viewModelScope.launch(Dispatchers.IO) {
            val urls = listOf(
                "${dataUtil.baseUrl.trimEnd('/')}/api/iphone/",
                "https://www.vpngate.net/api/iphone/",
                "http://www.vpngate.net/api/iphone/"
            ).distinct()

            var csvResponse: String? = null
            var lastError: String = "Tidak ada respon"

            for (urlStr in urls) {
                try {
                    AppLogger.info("API", "Mengambil data: $urlStr")
                    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 15000
                        readTimeout = 30000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Android) VPNGATEr/1.0")
                    }
                    val code = conn.responseCode
                    if (code in 200..299) {
                        val text = conn.inputStream.bufferedReader().use { it.readText() }
                        conn.disconnect()
                        if (text.contains("*vpn_servers")) {
                            csvResponse = text
                            AppLogger.success("API", "HTTP $code dari $urlStr (${text.length} bytes)")
                            break
                        } else {
                            lastError = "Respon dari $urlStr bukan CSV *vpn_servers"
                            AppLogger.warn("API", lastError)
                        }
                    } else {
                        lastError = "HTTP $code dari $urlStr"
                        AppLogger.warn("API", lastError)
                        conn.disconnect()
                    }
                } catch (e: Exception) {
                    lastError = "${e.javaClass.simpleName}: ${e.message}"
                    AppLogger.error("API", "Gagal $urlStr -> $lastError")
                    Log.e(TAG, "Failed fetching $urlStr", e)
                }
            }

            if (csvResponse == null) {
                AppLogger.error("API", "Semua endpoint gagal. Error terakhir: $lastError")
                isFetching = false
                isError.postValue(true)
                isLoading.postValue(false)
                return@launch
            }

            try {
                val parsedList = parseCsv(csvResponse)
                if (parsedList.size() == 0) {
                    AppLogger.error("CSV", "CSV diterima tetapi 0 server berhasil di-parse")
                    isError.postValue(true)
                } else {
                    dataUtil.connectionsCache = parsedList
                    vpnGateConnectionList.postValue(parsedList)
                    isError.postValue(false)
                    AppLogger.success("CSV", "Berhasil mem-parse ${parsedList.size()} server")
                }
            } catch (e: Exception) {
                AppLogger.error("CSV", "Error parsing CSV/DB: ${e.javaClass.simpleName}: ${e.message}")
                Log.e(TAG, "Error parsing CSV", e)
                isError.postValue(true)
            } finally {
                isFetching = false
                isLoading.postValue(false)
            }
        }
    }

    private fun parseCsv(csvText: String): VPNGateConnectionList {
        val list = VPNGateConnectionList()
        val dao = (getApplication<Application>() as App).vpnGateItemDao
        val lines = csvText.lines()
        val itemsToInsert = mutableListOf<com.vpngater.app.models.VPNGateItem>()

        for (i in 2 until lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty() || line.startsWith("*")) continue
            val conn = VPNGateConnection.fromCsv(line) ?: continue
            list.add(conn)
            try {
                itemsToInsert.add(conn.toVPNGateItem())
            } catch (_: Exception) {
                // Abaikan item tunggal yang gagal dikonversi
            }
        }

        if (itemsToInsert.isNotEmpty()) {
            try {
                dao.deleteAll()
                itemsToInsert.forEach { item ->
                    dao.insert(item)
                }
            } catch (e: Exception) {
                AppLogger.warn("DB", "Gagal menyimpan ke Room DB: ${e.message}")
            }
        }

        return list
    }

    companion object {
        private const val TAG = "ConnectionListVM"
    }
}