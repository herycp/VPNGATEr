package com.vpngater.app.models

data class Captcha(
    val answer: Int,
    val secret: String,
)