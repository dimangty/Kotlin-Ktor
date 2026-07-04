package com.example.kursovikkmp.auth.data

import com.example.kursovikkmp.auth.domain.AuthError
import com.example.kursovikkmp.auth.domain.AuthPinDevice
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.auth.domain.SignUpData
import com.example.kursovikkmp.settings.AppSettings
import kotlinx.coroutines.delay

class AuthServiceImpl(
    private val appSettings: AppSettings,
) : AuthService {

    override fun hasConfiguredPin(): Boolean =
        appSettings.getString(KEY_DEVICE_PIN_HASH).isNotEmpty()

    override suspend fun login(email: String, password: String): Result<Unit> {
        if (!email.contains("@") || password.length < 6) {
            return Result.failure(AuthError.InvalidCredentials)
        }

        delay(400)
        return Result.success(Unit)
    }

    override suspend fun signUp(data: SignUpData): Result<Unit> {
        if (data.fullName.length < 2 || !data.email.contains("@") || data.password.length < 6) {
            return Result.failure(AuthError.InvalidData)
        }

        delay(600)
        return Result.success(Unit)
    }

    override suspend fun createPin(pin: String): Result<Unit> {
        delay(500)
        if (!pin.isValidPin()) {
            return Result.failure(AuthError.InvalidPin)
        }

        appSettings.putString(KEY_DEVICE_PIN_HASH, pin.stableDemoHash())
        appSettings.putString(KEY_DEVICE_NAME, DEFAULT_DEVICE_NAME)
        appSettings.putString(KEY_DEVICE_LAST_USED, "только что")
        return Result.success(Unit)
    }

    override suspend fun loginByPin(pin: String): Result<Unit> {
        delay(500)
        val savedPinHash = appSettings.getString(KEY_DEVICE_PIN_HASH)
        return if (savedPinHash.isNotEmpty() && savedPinHash == pin.stableDemoHash()) {
            appSettings.putString(KEY_DEVICE_LAST_USED, "только что")
            Result.success(Unit)
        } else {
            Result.failure(AuthError.InvalidPin)
        }
    }

    override fun getPinDevices(): List<AuthPinDevice> {
        if (!hasConfiguredPin()) {
            return emptyList()
        }

        return listOf(
            AuthPinDevice(
                id = DEMO_DEVICE_ID,
                name = appSettings.getString(KEY_DEVICE_NAME, DEFAULT_DEVICE_NAME),
                lastUsedText = appSettings.getString(KEY_DEVICE_LAST_USED, "сегодня"),
                isCurrent = true,
            ),
        )
    }

    override fun revokePinDevice(deviceId: String) {
        if (deviceId != DEMO_DEVICE_ID) {
            return
        }

        appSettings.remove(KEY_DEVICE_PIN_HASH)
        appSettings.remove(KEY_DEVICE_NAME)
        appSettings.remove(KEY_DEVICE_LAST_USED)
    }

    override suspend fun logout() {
        appSettings.remove(KEY_DEVICE_PIN_HASH)
        appSettings.remove(KEY_DEVICE_NAME)
        appSettings.remove(KEY_DEVICE_LAST_USED)
    }

    private fun String.isValidPin(): Boolean =
        length == 4 && all { it.isDigit() } && this !in setOf("0000", "1234")

    private fun String.stableDemoHash(): String {
        var hash = FNV_OFFSET_BASIS
        "$PIN_HASH_SALT:$this".forEach { char ->
            hash = hash xor char.code.toUInt()
            hash *= FNV_PRIME
        }
        return hash.toString(radix = 16)
    }

    private companion object {
        const val KEY_DEVICE_PIN_HASH = "auth_device_pin_hash"
        const val KEY_DEVICE_NAME = "auth_device_name"
        const val KEY_DEVICE_LAST_USED = "auth_device_last_used"
        const val DEMO_DEVICE_ID = "current-device"
        const val DEFAULT_DEVICE_NAME = "Текущее устройство"
        const val PIN_HASH_SALT = "shopkmp-demo-device-pin"
        const val FNV_OFFSET_BASIS = 2166136261u
        const val FNV_PRIME = 16777619u
    }
}
