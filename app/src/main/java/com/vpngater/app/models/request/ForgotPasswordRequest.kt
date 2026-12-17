package com.vpngater.app.models.request

import com.vpngater.app.models.Captcha

data class ForgotPasswordRequest(
    val email: String,
    val captcha: Captcha
)
