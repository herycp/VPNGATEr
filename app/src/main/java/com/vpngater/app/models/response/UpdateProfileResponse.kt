package com.vpngater.app.models.response

import com.vpngater.app.models.User

data class UpdateProfileResponse(
    val result: Boolean,
    val errorCode: Int?,
    val user: User?
)
