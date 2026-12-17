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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class ConnectionListViewModel(application: Application) : BaseViewModel(application) {
    companion object {
        const val TAG = "VPNGateViewModel"
        private const val PRIMARY_API_URL = "https://www.vpngate.net/api/iphone/"
        private const val FALLBACK_API_URL = "http://www.vpngate.net/api/iphone/"
    }

    var dataUtil: DataUtil = App.instance!!.dataUtil!!

    val vpnGateConnectionList = MutableLiveData<VPNGateConnectionList>()
    val isError: MutableLiveData<Boolean> = MutableLiveData(false)
    val loadProgress: MutableLiveData<Int> = MutableLiveData(0)
    val loadStage: MutableLiveData<String> = MutableLiveData("")

    private val isFetching = AtomicBoolean(false)
    private var fetchJob: Job? = null

    init {
        vpnGateConnectionList.value = dataUtil.connectionsCache
    }

    private fun parseConnectionList(str: String?): VPNGateConnectionList {
        val list = VPNGateConnectionList()
        if (str.isNullOrBlank()) return list

        val rawLines = str.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("*") && !it.startsWith("#") }
            .toList()
        val total = rawLines.size.coerceAtLeast(1)

        var br: BufferedReader? = null
        try {
            rawLines.forEachIndexed { index, currentLine ->
                val connection = VPNGateConnection.fromCsv(currentLine)
                if (connection != null) {
                    list.add(connection)
                }
                if (index % 5 == 0 || index == total - 1) {
                    val percent = 60 + ((index + 1) * 25 / total)
                    loadProgress.postValue(percent)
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

            val totalBytes = conn.contentLengthLong
            val buffer = ByteArray(8 * 1024)
            val output = ByteArrayOutputStream()
            var downloadedBytes = 0L
            var lastReportedPercent = -1

            BufferedInputStream(conn.inputStream).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    downloadedBytes += read

                    val dlPercent = if (totalBytes > 0) {
                        ((downloadedBytes * 60) / totalBytes).toInt().coerceIn(1, 60)
                    } else {
                        // Estimasi jika server tidak mengirim Content-Length (~1.2 MB)
                        ((downloadedBytes * 60) / (1200 * 1024)).toInt().coerceIn(1, 58)
                    }

                    if (dlPercent != lastReportedPercent) {
                        lastReportedPercent = dlPercent
                        loadProgress.postValue(dlPercent)
                    }
                }
            }
            loadProgress.postValue(60)
            output.toString(Charsets.UTF_8.name())
        } finally {
            conn.disconnect()
        }
    }

    fun getAPIData() {
        if (!isFetching.compareAndSet(false, true)) {
            Log.d(TAG, "Skip duplicate getAPIData() call while already loading")
            return
        }

        Log.d(TAG, "Start vpnItem from API")
        AppLogger.info("API", "Meminta daftar server dari $PRIMARY_API_URL")
        isLoading.value = true
        isError.value = false
        loadProgress.value = 0
        loadStage.value = "Mengunduh daftar server..."

        fetchJob = viewModelScope.launch {
            try {
                val csvString = withContext(Dispatchers.IO) {
                    try {
                        fetchCsvFromUrl(PRIMARY_API_URL)
                    } catch (primaryErr: Exception) {
                        AppLogger.warn("API", "HTTPS gagal (${primaryErr.message}), coba HTTP...")
                        loadProgress.postValue(5)
                        fetchCsvFromUrl(FALLBACK_API_URL)
                    }
                }

                loadStage.value = "Memproses data server..."
                val connectionList = withContext(Dispatchers.Default) {
                    parseConnectionList(csvString)
                }

                if (connectionList.size() == 0) {
                    AppLogger.error("API", "Daftar server kosong (0 item ter-parse)")
                    isError.postValue(true)
                } else {
                    loadStage.value = "Menyimpan ke database..."
                    loadProgress.value = 90
                    val itemsToInsert = withContext(Dispatchers.Default) {
                        connectionList.toVPNGateItems()
                    }
                    withContext(Dispatchers.IO) {
                        val dao = App.instance!!.vpnGateItemDao
                        dao.deleteAll()
                        dao.insertAll(*itemsToInsert.toTypedArray())
                        val itemCount = dao.count()
                        Log.i(TAG, "Total item: ${itemsToInsert.size}. Total in database: $itemCount")
                        AppLogger.success("API", "Berhasil memuat $itemCount server")
                        dataUtil.connectionsCache = connectionList
                    }
                    loadProgress.value = 100
                    vpnGateConnectionList.value = connectionList
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Got exception when get connection list", e)
                AppLogger.error("API", "Gagal mengambil data server: ${e.message}")
                isError.postValue(true)
            } finally {
                isFetching.set(false)
                isLoading.postValue(false)
            }
        }
    }
}
