package com.example.kursovikkmp.profile.data

import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.profile.AddressDto
import com.example.kursovikkmp.network.profile.ProfileApi
import com.example.kursovikkmp.network.profile.UpdateProfileRequest
import com.example.kursovikkmp.network.profile.UpsertAddressRequest
import com.example.kursovikkmp.profile.domain.CustomerProfile
import com.example.kursovikkmp.profile.domain.PinDevice
import com.example.kursovikkmp.profile.domain.ProfileRepository
import com.example.kursovikkmp.remoteresult.RemoteResult

class BackendProfileRepository(
    private val profileApi: ProfileApi,
    private val backendSession: BackendSession,
) : ProfileRepository {

    override suspend fun getProfile(): CustomerProfile {
        if (backendSession.accessToken.isBlank()) return CustomerProfile()

        val addressesById = loadAddresses().associate { it.id to it.toText() }
        return when (val response = profileApi.getProfile()) {
            is RemoteResult.Success ->
                CustomerProfile(
                    fullName = response.data.fullName,
                    email = response.data.email,
                    phone = response.data.phone,
                    defaultAddress = response.data.defaultAddressId?.let(addressesById::get).orEmpty(),
                )

            is RemoteResult.Error -> CustomerProfile()
        }
    }

    override suspend fun updateProfile(fullName: String, phone: String, defaultAddress: String): CustomerProfile {
        if (backendSession.accessToken.isBlank()) return CustomerProfile()

        val addressId = if (defaultAddress.isBlank()) {
            null
        } else {
            when (val addressResponse = profileApi.createAddress(defaultAddress.toAddressRequest())) {
                is RemoteResult.Success -> addressResponse.data.id
                is RemoteResult.Error -> return getProfile()
            }
        }

        return when (
            val response = profileApi.updateProfile(
                UpdateProfileRequest(
                    fullName = fullName,
                    phone = phone,
                    defaultAddressId = addressId,
                ),
            )
        ) {
            is RemoteResult.Success ->
                CustomerProfile(
                    fullName = response.data.fullName,
                    email = response.data.email,
                    phone = response.data.phone,
                    defaultAddress = defaultAddress,
                )

            is RemoteResult.Error -> getProfile()
        }
    }

    override suspend fun getPinDevices(): List<PinDevice> {
        if (backendSession.accessToken.isBlank()) return emptyList()

        return when (val response = profileApi.getPinDevices()) {
            is RemoteResult.Success ->
                response.data.map { PinDevice(it.deviceId, it.deviceName, it.lastUsedAt) }

            is RemoteResult.Error -> emptyList()
        }
    }

    private suspend fun loadAddresses(): List<AddressDto> =
        when (val response = profileApi.getAddresses()) {
            is RemoteResult.Success -> response.data
            is RemoteResult.Error -> emptyList()
        }

    private fun String.toAddressRequest(): UpsertAddressRequest {
        val normalized = trim()
        return UpsertAddressRequest(
            city = normalized.substringBefore(",").ifBlank { normalized },
            street = normalized.substringAfter(",", "").trim().ifBlank { normalized },
            house = "1",
        )
    }

    private fun AddressDto.toText(): String =
        listOf(city, street, house, apartment)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .joinToString(", ")
}
