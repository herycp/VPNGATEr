package com.vpngater.app.models.request

import com.vpngater.app.models.Captcha
import com.vpngater.app.models.UserRegister

data class RegisterRequest(
    val user: UserRegister,
    val captcha: Captcha
)