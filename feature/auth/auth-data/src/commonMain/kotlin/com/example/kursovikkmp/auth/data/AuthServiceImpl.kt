package com.example.kursovikkmp.auth.data

import com.example.kursovikkmp.auth.domain.AuthError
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
        return Result.success(Unit)
    }

    override suspend fun loginByPin(pin: String): Result<Unit> {
        delay(500)
        val savedPinHash = appSettings.getString(KEY_DEVICE_PIN_HASH)
        return if (savedPinHash.isNotEmpty() && savedPinHash == pin.stableDemoHash()) {
            Result.success(Unit)
        } else {
            Result.failure(AuthError.InvalidPin)
        }
    }

    override suspend fun logout() {
        appSettings.remove(KEY_DEVICE_PIN_HASH)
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
        const val PIN_HASH_SALT = "shopkmp-demo-device-pin"
        const val FNV_OFFSET_BASIS = 2166136261u
        const val FNV_PRIME = 16777619u
    }
}
