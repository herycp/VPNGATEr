package com.vpngater.app.models.request

import com.vpngater.app.models.DeviceInfo

data class DeviceAddRequest(
    val fcmPushId: String,
    val sessionId: String,
    val platform: String,
    val notificationSetting: DeviceInfo.NotificationSetting
)