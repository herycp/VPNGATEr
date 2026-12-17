package com.vpngater.app.models.response

import com.vpngater.app.models.ConnectedSession

data class ListSessionResponse(
    val listSession: LinkedHashSet<ConnectedSession>
)