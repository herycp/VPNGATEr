package com.vpngater.app.models.response

import com.vpngater.app.models.DeviceInfo

data class SetNotificationSettingResponse(
    val saved: Boolean,
    val userDevice: DeviceInfo
)
