package com.vpngater.app.models.response

import com.vpngater.app.models.User

data class UserLoginResponse(
    val status: Int,
    val code: Int?,
    val sessionId: String?,
    val user: User?
)
