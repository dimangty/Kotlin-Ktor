package com.example.kursovikkmp.settings

import com.russhwolf.settings.NSUserDefaultsSettings
import org.koin.core.module.Module
import org.koin.dsl.module

actual val moduleSettings: Module = module {
    single {
        AppSettings(
            NSUserDefaultsSettings.Factory()
                .create(name = SETTINGS_NAME)
        )
    }
}

private const val SETTINGS_NAME = "shopkmp_settings"
