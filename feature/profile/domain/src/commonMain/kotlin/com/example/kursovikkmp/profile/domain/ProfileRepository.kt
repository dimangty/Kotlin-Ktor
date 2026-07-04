package com.example.kursovikkmp.profile.domain

interface ProfileRepository {
    suspend fun getProfile(): CustomerProfile
    suspend fun updateProfile(fullName: String, phone: String, defaultAddress: String): CustomerProfile
    suspend fun getPinDevices(): List<PinDevice>
}
