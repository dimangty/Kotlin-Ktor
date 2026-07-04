package com.example.kursovikkmp.profile.data

import com.example.kursovikkmp.profile.domain.CustomerProfile
import com.example.kursovikkmp.profile.domain.PinDevice
import com.example.kursovikkmp.profile.domain.ProfileRepository

class InMemoryProfileRepository : ProfileRepository {
    private var profile = CustomerProfile(
        fullName = "",
        email = "",
        phone = "",
        defaultAddress = "",
    )

    override suspend fun getProfile(): CustomerProfile =
        profile

    override suspend fun updateProfile(fullName: String, phone: String, defaultAddress: String): CustomerProfile {
        profile = profile.copy(
            fullName = fullName,
            phone = phone,
            defaultAddress = defaultAddress,
        )
        return profile
    }

    override suspend fun getPinDevices(): List<PinDevice> = emptyList()
}
