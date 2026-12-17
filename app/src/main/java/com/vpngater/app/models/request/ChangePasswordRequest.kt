package com.vpngater.app.models.request

data class ChangePasswordRequest(
    val password: String,
    val newpassword: String
)
