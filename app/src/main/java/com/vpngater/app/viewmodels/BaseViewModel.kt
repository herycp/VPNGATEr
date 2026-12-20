package com.vpngater.app.viewmodels

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import com.vpngater.app.App
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.converter.scalars.ScalarsConverterFactory
import java.util.concurrent.TimeUnit

open class BaseViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        const val TAG = "BaseViewModel"
        const val ITEM_PER_PAGE = 30
        const val PARAMS_USER_PLATFORM = "Android"
        const val MAX_RETRY_COUNT = 3
        private const val FALLBACK_BASE_URL = "https://www.vpngate.net/"
    }

    var isLoading: MutableLiveData<Boolean> = MutableLiveData(false)

    private fun processRequest(chain: Interceptor.Chain, retryCount: Int = 0): okhttp3.Response {
        try {
            val request = chain.request().newBuilder().build()
            return chain.proceed(request)
        } catch (th: Throwable) {
            Log.e(TAG, "Got exception when process interceptor", th)
            if (retryCount < MAX_RETRY_COUNT) {
                return processRequest(chain, retryCount + 1)
            }
            throw th
        }
    }

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain -> processRequest(chain) }
        .build()

    private fun resolveBaseUrl(): String {
        val raw = App.instance?.dataUtil?.baseUrl.orEmpty().trim()
        if (raw.isEmpty()) return FALLBACK_BASE_URL
        return if (raw.endsWith("/")) raw else "$raw/"
    }

    var retrofit: Retrofit = Retrofit.Builder()
        .baseUrl(resolveBaseUrl())
        .client(httpClient)
        .addConverterFactory(ScalarsConverterFactory.create())
        .addConverterFactory(GsonConverterFactory.create())
        .build()
}
