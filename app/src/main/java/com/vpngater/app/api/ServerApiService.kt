package com.vpngater.app.api

import retrofit2.http.GET
import retrofit2.http.Query
import com.vpngater.app.models.response.LoadServerResponse

interface ServerApiService {
    @GET("server/list")
    suspend fun loadServer(
        @Query("take") take: Int,
        @Query("skip") skip: Int? = 0
    ): LoadServerResponse
}