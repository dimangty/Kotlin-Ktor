package com.example.kursovikkmp.network.profile

import com.example.kursovikkmp.network.api.ApiRoute
import com.example.kursovikkmp.network.api.request.GetRequest
import com.example.kursovikkmp.network.api.request.PostRequest
import com.example.kursovikkmp.network.api.request.PutRequest
import com.example.kursovikkmp.remoteresult.RemoteResult

class ProfileApi internal constructor(
    private val getRequest: GetRequest,
    private val postRequest: PostRequest,
    private val putRequest: PutRequest,
) {
    suspend fun getProfile(): RemoteResult<UserDto> =
        getRequest.get(path = ApiRoute.PROFILE, requiresAuth = true)

    suspend fun updateProfile(request: UpdateProfileRequest): RemoteResult<UserDto> =
        putRequest.put(path = ApiRoute.PROFILE, body = request, requiresAuth = true)

    suspend fun createAddress(request: UpsertAddressRequest): RemoteResult<AddressDto> =
        postRequest.post(path = ApiRoute.ADDRESSES, body = request, requiresAuth = true)

    suspend fun updateAddress(addressId: String, request: UpsertAddressRequest): RemoteResult<AddressDto> =
        putRequest.put(path = "${ApiRoute.ADDRESSES}/$addressId", body = request, requiresAuth = true)

    suspend fun getAddresses(): RemoteResult<List<AddressDto>> =
        getRequest.get(path = ApiRoute.ADDRESSES, requiresAuth = true)

    suspend fun getPinDevices(): RemoteResult<List<DevicePinDto>> =
        getRequest.get(path = "${ApiRoute.AUTH}/pin/devices", requiresAuth = true)
}
