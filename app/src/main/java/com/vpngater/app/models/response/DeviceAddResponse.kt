package com.vpngater.app.models.response

import com.vpngater.app.models.DeviceInfo

data class DeviceAddResponse(
    val result: Boolean,
    val exist: Boolean?,
    val userDevice: DeviceInfo?
)
