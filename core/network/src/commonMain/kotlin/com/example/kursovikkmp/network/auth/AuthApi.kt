package com.example.kursovikkmp.network.auth

import com.example.kursovikkmp.network.api.ApiRoute
import com.example.kursovikkmp.network.api.request.DeleteRequest
import com.example.kursovikkmp.network.api.request.GetRequest
import com.example.kursovikkmp.network.api.request.PostRequest
import com.example.kursovikkmp.network.api.request.PutRequest
import com.example.kursovikkmp.network.profile.UserDto
import com.example.kursovikkmp.remoteresult.RemoteResult

class AuthApi internal constructor(
    private val getRequest: GetRequest,
    private val postRequest: PostRequest,
    private val putRequest: PutRequest,
    private val deleteRequest: DeleteRequest,
) {
    suspend fun login(request: LoginRequest): RemoteResult<TokenResponse> =
        postRequest.post(path = "${ApiRoute.AUTH}/login", body = request)

    suspend fun register(request: RegisterRequest): RemoteResult<TokenResponse> =
        postRequest.post(path = "${ApiRoute.AUTH}/register", body = request)

    suspend fun refresh(request: RefreshRequest): RemoteResult<TokenResponse> =
        postRequest.post(path = "${ApiRoute.AUTH}/refresh", body = request)

    // M1: тихое восстановление сессии на старте приложения.
    suspend fun getSession(): RemoteResult<UserDto> =
        getRequest.get(path = "${ApiRoute.AUTH}/session", requiresAuth = true)

    suspend fun createPin(request: PinSetRequest): RemoteResult<Unit> =
        postRequest.post(path = "${ApiRoute.AUTH}/pin", body = request, requiresAuth = true)

    suspend fun changePin(request: PinChangeRequest): RemoteResult<Unit> =
        putRequest.put(path = "${ApiRoute.AUTH}/pin", body = request, requiresAuth = true)

    suspend fun loginByPin(request: PinLoginRequest): RemoteResult<TokenResponse> =
        postRequest.post(path = "${ApiRoute.AUTH}/pin/login", body = request)

    suspend fun getPinDevices(): RemoteResult<List<DevicePinResponse>> =
        getRequest.get(path = "${ApiRoute.AUTH}/pin/devices", requiresAuth = true)

    suspend fun revokePinDevice(deviceId: String): RemoteResult<Unit> =
        deleteRequest.delete(path = "${ApiRoute.AUTH}/pin/devices/$deviceId", requiresAuth = true)

    suspend fun logout(request: LogoutRequest): RemoteResult<Unit> =
        postRequest.post(path = "${ApiRoute.AUTH}/logout", body = request, requiresAuth = true)
}
