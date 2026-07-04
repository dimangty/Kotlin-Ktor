package com.example.kursovikkmp.profile.domain

interface ProfileRepository {
    fun getProfile(): CustomerProfile
    fun updateProfile(fullName: String, phone: String, defaultAddress: String): CustomerProfile
    fun getPinDevices(): List<PinDevice>
}
