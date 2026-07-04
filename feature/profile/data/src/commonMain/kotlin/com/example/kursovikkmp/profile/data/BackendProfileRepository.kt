package com.example.kursovikkmp.profile.data

import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.NetworkSettings
import com.example.kursovikkmp.profile.domain.CustomerProfile
import com.example.kursovikkmp.profile.domain.PinDevice
import com.example.kursovikkmp.profile.domain.ProfileRepository
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable

class BackendProfileRepository(
    private val httpClient: HttpClient,
    private val networkSettings: NetworkSettings,
    private val backendSession: BackendSession,
) : ProfileRepository {
    private val fallback = InMemoryProfileRepository()

    override fun getProfile(): CustomerProfile =
        runBackend {
            val user = httpClient.get(networkSettings.profileUrl) { bearer() }.body<UserDto>()
            CustomerProfile(
                fullName = user.fullName,
                email = user.email,
                phone = user.phone,
                defaultAddress = user.defaultAddressId.orEmpty(),
            )
        } ?: fallback.getProfile()

    override fun updateProfile(fullName: String, phone: String, defaultAddress: String): CustomerProfile =
        runBackend {
            val addressId = if (defaultAddress.isBlank()) null else createAddress(defaultAddress)
            val user = httpClient.put(networkSettings.profileUrl) {
                bearer()
                contentType(ContentType.Application.Json)
                setBody(UpdateProfileRequest(fullName = fullName, phone = phone, defaultAddressId = addressId))
            }.body<UserDto>()
            CustomerProfile(
                fullName = user.fullName,
                email = user.email,
                phone = user.phone,
                defaultAddress = defaultAddress,
            )
        } ?: fallback.updateProfile(fullName, phone, defaultAddress)

    override fun getPinDevices(): List<PinDevice> =
        runBackend {
            httpClient.get("${networkSettings.authUrl}/pin/devices") { bearer() }
                .body<List<DevicePinDto>>()
                .map { PinDevice(it.deviceId, it.deviceName, it.lastUsedAt) }
        } ?: fallback.getPinDevices()

    private suspend fun createAddress(address: String): String {
        val normalized = address.trim()
        return httpClient.post(networkSettings.addressesUrl) {
            bearer()
            contentType(ContentType.Application.Json)
            setBody(
                UpsertAddressRequest(
                    city = normalized.substringBefore(",").ifBlank { normalized },
                    street = normalized.substringAfter(",", "").trim().ifBlank { normalized },
                    house = "1",
                ),
            )
        }.body<AddressDto>().id
    }

    private fun <T> runBackend(block: suspend () -> T): T? =
        runCatching {
            if (backendSession.accessToken.isBlank()) return null
            runBlocking { block() }
        }.getOrNull()

    private fun io.ktor.client.request.HttpRequestBuilder.bearer() {
        header(HttpHeaders.Authorization, "Bearer ${backendSession.accessToken}")
    }
}

@Serializable
private data class UserDto(
    val id: String,
    val email: String,
    val fullName: String,
    val phone: String,
    val avatarUrl: String? = null,
    val defaultAddressId: String? = null,
    val createdAt: String,
)

@Serializable
private data class UpdateProfileRequest(val fullName: String, val phone: String, val defaultAddressId: String? = null)

@Serializable
private data class UpsertAddressRequest(val city: String, val street: String, val house: String, val apartment: String = "", val comment: String? = null)

@Serializable
private data class AddressDto(val id: String, val userId: String, val city: String, val street: String, val house: String, val apartment: String, val comment: String? = null)

@Serializable
private data class DevicePinDto(val deviceId: String, val deviceName: String, val createdAt: String, val lastUsedAt: String, val lockedUntil: String? = null)
