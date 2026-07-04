package com.example.kursovikkmp.profile.data

import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.profile.ProfileApi
import com.example.kursovikkmp.network.profile.UpdateProfileRequest
import com.example.kursovikkmp.network.profile.UpsertAddressRequest
import com.example.kursovikkmp.profile.domain.CustomerProfile
import com.example.kursovikkmp.profile.domain.PinDevice
import com.example.kursovikkmp.profile.domain.ProfileRepository
import com.example.kursovikkmp.remoteresult.RemoteResult
import kotlinx.coroutines.runBlocking

class BackendProfileRepository(
    private val profileApi: ProfileApi,
    private val backendSession: BackendSession,
) : ProfileRepository {
    private val fallback = InMemoryProfileRepository()

    override fun getProfile(): CustomerProfile =
        runBackend {
            when (val response = profileApi.getProfile()) {
                is RemoteResult.Success ->
                    CustomerProfile(
                        fullName = response.data.fullName,
                        email = response.data.email,
                        phone = response.data.phone,
                        defaultAddress = response.data.defaultAddressId.orEmpty(),
                    )

                is RemoteResult.Error -> null
            }
        } ?: fallback.getProfile()

    override fun updateProfile(fullName: String, phone: String, defaultAddress: String): CustomerProfile =
        runBackend {
            val addressId = if (defaultAddress.isBlank()) {
                null
            } else {
                when (
                    val addressResponse = profileApi.createAddress(defaultAddress.toAddressRequest())
                ) {
                    is RemoteResult.Success -> addressResponse.data.id
                    is RemoteResult.Error -> return@runBackend null
                }
            }

            when (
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

                is RemoteResult.Error -> null
            }
        } ?: fallback.updateProfile(fullName, phone, defaultAddress)

    override fun getPinDevices(): List<PinDevice> =
        runBackend {
            when (val response = profileApi.getPinDevices()) {
                is RemoteResult.Success ->
                    response.data.map { PinDevice(it.deviceId, it.deviceName, it.lastUsedAt) }

                is RemoteResult.Error -> null
            }
        } ?: fallback.getPinDevices()

    private fun <T> runBackend(block: suspend () -> T?): T? =
        runCatching {
            if (backendSession.accessToken.isBlank()) return null
            runBlocking { block() }
        }.getOrNull()

    private fun String.toAddressRequest(): UpsertAddressRequest {
        val normalized = trim()
        return UpsertAddressRequest(
            city = normalized.substringBefore(",").ifBlank { normalized },
            street = normalized.substringAfter(",", "").trim().ifBlank { normalized },
            house = "1",
        )
    }
}
