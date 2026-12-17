package com.vpngater.app.api

import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query
import com.vpngater.app.models.request.PurchaseCreateRequest
import com.vpngater.app.models.response.CreatePurchaseResponse
import com.vpngater.app.models.response.PurchaseListResponse

interface PurchaseApiService {
    @POST("purchase/create")
    suspend fun createPurchase(
        @Body purchaseCreateRequest: PurchaseCreateRequest,
        @Query("version") version: String?
    ): CreatePurchaseResponse

    @GET("purchase/list")
    suspend fun listPurchase(
        @Query("take") take: Int,
        @Query("skip") skip: Int?
    ): PurchaseListResponse
}