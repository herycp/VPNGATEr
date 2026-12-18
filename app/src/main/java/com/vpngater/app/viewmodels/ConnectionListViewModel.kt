package com.vpngater.app.viewmodels

import android.app.Application
import android.util.Log
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.vpngater.app.App
import com.vpngater.app.models.VPNGateConnectionList
import com.vpngater.app.utils.AppLogger
import com.vpngater.app.utils.DataUtil
import com.vpngater.app.utils.MirrorParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class ConnectionListViewModel(application: Application) : BaseViewModel(application) {
    companion object {
        const val TAG = "VPNGateViewModel"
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

    private fun fetchRawFromUrl(targetUrl: String): String {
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

    /**
     * Saat aplikasi dibuka, LANGSUNG muat dari URL yang tersimpan di Setting (effectiveApiUrl).
     * Tidak mengunduh source-link.json otomatis agar loading cepat dan hemat kuota.
     */
    fun getAPIData() {
        if (!isFetching.compareAndSet(false, true)) {
            Log.d(TAG, "Skip duplicate getAPIData() call while already loading")
            return
        }

        val activeUrl = dataUtil.effectiveApiUrl
        val isCustom = dataUtil.useCustomMirror && dataUtil.customMirrorUrl.isNotBlank()
        AppLogger.info("API", "Meminta daftar server dari ${if (isCustom) "[Kustom] " else ""}$activeUrl")

        isLoading.value = true
        isError.value = false
        loadProgress.value = 0
        loadStage.value = "Mengunduh daftar server..."

        fetchJob = viewModelScope.launch {
            try {
                val rawResponse = withContext(Dispatchers.IO) {
                    try {
                        fetchRawFromUrl(activeUrl)
                    } catch (primaryErr: Exception) {
                        AppLogger.warn("API", "Sumber utama gagal (${primaryErr.message}), fallback ke resmi...")
                        loadProgress.postValue(5)
                        if (activeUrl != DataUtil.OFFICIAL_API_URL) {
                            try {
                                fetchRawFromUrl(DataUtil.OFFICIAL_API_URL)
                            } catch (_: Exception) {
                                fetchRawFromUrl(DataUtil.OFFICIAL_API_FALLBACK_URL)
                            }
                        } else {
                            fetchRawFromUrl(DataUtil.OFFICIAL_API_FALLBACK_URL)
                        }
                    }
                }

                loadStage.value = "Memproses data server..."
                val connectionList = withContext(Dispatchers.Default) {
                    MirrorParser.parseServers(rawResponse) { progress ->
                        loadProgress.postValue(progress)
                    }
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