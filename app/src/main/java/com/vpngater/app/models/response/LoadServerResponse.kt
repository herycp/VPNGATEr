package com.vpngater.app.models.response

import com.vpngater.app.models.PaidServer

data class LoadServerResponse(
    val listServer: LinkedHashSet<PaidServer>,
    val countServer: Int
)
