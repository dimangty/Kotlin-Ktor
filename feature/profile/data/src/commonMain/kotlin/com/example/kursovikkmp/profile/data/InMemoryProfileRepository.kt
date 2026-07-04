package com.example.kursovikkmp.profile.data

import com.example.kursovikkmp.profile.domain.CustomerProfile
import com.example.kursovikkmp.profile.domain.PinDevice
import com.example.kursovikkmp.profile.domain.ProfileRepository

class InMemoryProfileRepository : ProfileRepository {
    private var profile = CustomerProfile(
        fullName = "Иван Петров",
        email = "user@example.com",
        phone = "+7 913 000-00-00",
        defaultAddress = "Новосибирск, Красный проспект, 1",
    )

    override fun getProfile(): CustomerProfile =
        profile

    override fun updateProfile(fullName: String, phone: String, defaultAddress: String): CustomerProfile {
        profile = profile.copy(
            fullName = fullName,
            phone = phone,
            defaultAddress = defaultAddress,
        )
        return profile
    }

    override fun getPinDevices(): List<PinDevice> =
        listOf(
            PinDevice(
                deviceId = "local-device",
                deviceName = "Текущее устройство",
                lastUsedAt = "Сегодня",
            ),
        )
}
