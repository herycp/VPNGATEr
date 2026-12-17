package com.vpngater.app.models.request

data class UpdateProfileRequest(
    val fullname: String,
    val birthday: String,
    val timeZone: String
)
