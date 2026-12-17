package com.vpngater.app.models.request

data class ResetPasswordRequest(
    val resetPassToken: String,
    val password: String,
    val repassword: String
)
