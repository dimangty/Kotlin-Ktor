package com.example.kursovikkmp.settings

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.russhwolf.settings.SharedPreferencesSettings
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.dsl.module

actual val moduleSettings: Module = module {
    single {
        AppSettings(createEncryptedSettings(androidContext()))
    }
}

// Токены и сессионные данные хранятся в EncryptedSharedPreferences (AES-256),
// что соответствует ТЗ: "Refresh-токен хранится в защищённом хранилище устройства".
private fun createEncryptedSettings(context: Context): SharedPreferencesSettings {
    val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    val prefs = EncryptedSharedPreferences.create(
        context,
        SETTINGS_NAME,
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
    return SharedPreferencesSettings(prefs)
}

private const val SETTINGS_NAME = "shopkmp_secure_settings"
