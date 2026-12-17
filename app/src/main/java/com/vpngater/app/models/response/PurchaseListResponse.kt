package com.vpngater.app.models.response

import com.vpngater.app.models.PurchaseHistory

data class PurchaseListResponse(
    val listPurchase: ArrayList<PurchaseHistory>
)