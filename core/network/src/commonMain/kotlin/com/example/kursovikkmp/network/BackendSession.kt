package com.example.kursovikkmp.network

import com.example.kursovikkmp.settings.AppSettings
import kotlin.random.Random

class BackendSession(
    private val appSettings: AppSettings,
) {
    val accessToken: String
        get() = appSettings.getString(KEY_ACCESS_TOKEN)

    val refreshToken: String
        get() = appSettings.getString(KEY_REFRESH_TOKEN)

    val userId: String
        get() = appSettings.getString(KEY_USER_ID)

    val deviceId: String
        get() {
            val current = appSettings.getString(KEY_DEVICE_ID)
            // Миграция со старого формата "device-<hex>" на криптостойкий UUID v4.
            if (current.isNotBlank() && current.isUuid()) return current
            val generated = randomUuid()
            appSettings.putString(KEY_DEVICE_ID, generated)
            return generated
        }

    val isPinConfigured: Boolean
        get() = appSettings.getString(KEY_PIN_CONFIGURED) == "true"

    fun saveTokens(userId: String, accessToken: String, refreshToken: String) {
        appSettings.putString(KEY_USER_ID, userId)
        appSettings.putString(KEY_ACCESS_TOKEN, accessToken)
        appSettings.putString(KEY_REFRESH_TOKEN, refreshToken)
    }

    fun markPinConfigured(deviceName: String) {
        appSettings.putString(KEY_PIN_CONFIGURED, "true")
        appSettings.putString(KEY_DEVICE_NAME, deviceName)
        appSettings.putString(KEY_DEVICE_LAST_USED, "just_now")
    }

    fun markPinUsed() {
        appSettings.putString(KEY_DEVICE_LAST_USED, "just_now")
    }

    fun clearPin() {
        appSettings.remove(KEY_PIN_CONFIGURED)
        appSettings.remove(KEY_DEVICE_NAME)
        appSettings.remove(KEY_DEVICE_LAST_USED)
    }

    fun clearTokens() {
        appSettings.remove(KEY_USER_ID)
        appSettings.remove(KEY_ACCESS_TOKEN)
        appSettings.remove(KEY_REFRESH_TOKEN)
    }

    fun currentDeviceName(): String =
        appSettings.getString(KEY_DEVICE_NAME, DEFAULT_DEVICE_NAME)

    fun currentDeviceLastUsed(): String =
        appSettings.getString(KEY_DEVICE_LAST_USED, "today")

    private companion object {
        const val KEY_USER_ID = "backend_user_id"
        const val KEY_ACCESS_TOKEN = "backend_access_token"
        const val KEY_REFRESH_TOKEN = "backend_refresh_token"
        const val KEY_DEVICE_ID = "backend_device_id"
        const val KEY_PIN_CONFIGURED = "backend_pin_configured"
        const val KEY_DEVICE_NAME = "backend_device_name"
        const val KEY_DEVICE_LAST_USED = "backend_device_last_used"
        const val DEFAULT_DEVICE_NAME = "Текущее устройство"
    }
}

private fun String.isUuid(): Boolean =
    length == 36 &&
        this[8] == '-' && this[13] == '-' && this[18] == '-' && this[23] == '-' &&
        all { it.isHexDigit() || it == '-' }

private fun Char.isHexDigit(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

// Генерация UUID v4 (random) без внешних зависимостей.
// Криптостойкость зависит от качества Random; на JVM/Native это SecureRandom-backed.
internal fun randomUuid(): String {
    val bytes = ByteArray(16).also(Random::nextBytes)
    // Version 4, variant RFC 4122
    bytes[6] = (bytes[6].toInt() and 0x0F or 0x40).toByte()
    bytes[8] = (bytes[8].toInt() and 0x3F or 0x80).toByte()
    val hex = bytes.joinToString("") { "%02x".format(it) }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
}
