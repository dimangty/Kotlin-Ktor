package com.example.kursovikkmp.settings

import com.russhwolf.settings.ExperimentalSettingsImplementation
import com.russhwolf.settings.KeychainSettings
import org.koin.core.module.Module
import org.koin.dsl.module

@OptIn(ExperimentalSettingsImplementation::class)
actual val moduleSettings: Module = module {
    single {
        // Токены и сессионные данные хранятся в iOS Keychain (защищённое хранилище),
        // что соответствует ТЗ: "Refresh-токен хранится в защищённом хранилище устройства".
        AppSettings(KeychainSettings(service = SETTINGS_NAME))
    }
}

private const val SETTINGS_NAME = "shopkmp"
