package com.vpngater.app.api

import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import com.vpngater.app.models.User
import com.vpngater.app.models.request.ChangePasswordRequest
import com.vpngater.app.models.request.ForgotPasswordRequest
import com.vpngater.app.models.request.RegisterRequest
import com.vpngater.app.models.request.ResetPasswordRequest
import com.vpngater.app.models.request.UpdateProfileRequest
import com.vpngater.app.models.request.UserLoginRequest
import com.vpngater.app.models.response.CaptchaResponse
import com.vpngater.app.models.response.UpdateProfileResponse
import com.vpngater.app.models.response.UserActivateResponse
import com.vpngater.app.models.response.UserLoginResponse

interface UserApiService {
    @POST("user/login")
    suspend fun login(@Body userLoginRequest: UserLoginRequest): UserLoginResponse

    @GET("user/get")
    suspend fun fetchUser(): User

    @GET("user/logout")
    suspend fun logout()

    @DELETE("user/delete")
    suspend fun delete()

    @POST("user/profile")
    suspend fun updateProfile(@Body updateProfileRequest: UpdateProfileRequest): UpdateProfileResponse

    @POST("user/password/change")
    suspend fun changePass(@Body changePasswordRequest: ChangePasswordRequest)

    @POST("user/password-reset")
    suspend fun resetPassword(@Body resetPasswordRequest: ResetPasswordRequest)

    @GET("user/{userId}/activate/{activateCode}")
    suspend fun activateUser(
        @Path("userId") userId: String,
        @Path("activateCode") activateCode: String
    ): UserActivateResponse

    @POST("user/password/forgot")
    suspend fun forgotPassword(@Body forgotPasswordRequest: ForgotPasswordRequest)

    @GET("user/password-reset/{resetPassToken}")
    suspend fun checkResetPassToken(@Path("resetPassToken") resetPassToken: String)

    @POST("user/register")
    suspend fun register(@Body registerRequest: RegisterRequest, @Query("version") version: String?)

    @GET("user/captcha")
    suspend fun getCaptcha(
        @Query("width") width: Int? = 120,
        @Query("height") height: Int? = 90,
        @Query("fontSize") fontSize: Int? = 60
    ): CaptchaResponse
}