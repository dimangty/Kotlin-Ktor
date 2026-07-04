package com.example.kursovikkmp.auth.data

import com.example.kursovikkmp.auth.domain.AuthError
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.auth.domain.SignUpData
import kotlinx.coroutines.delay

class AuthServiceImpl : AuthService {
    private var devicePin: String? = null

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

        devicePin = pin
        return Result.success(Unit)
    }

    override suspend fun loginByPin(pin: String): Result<Unit> {
        delay(500)
        return if (devicePin != null && devicePin == pin) {
            Result.success(Unit)
        } else {
            Result.failure(AuthError.InvalidPin)
        }
    }

    override suspend fun logout() {
    }

    private fun String.isValidPin(): Boolean =
        length == 4 && all { it.isDigit() } && this !in setOf("0000", "1234")
}
