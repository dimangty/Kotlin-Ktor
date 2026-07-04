package com.example.kursovikkmp.settings

import com.russhwolf.settings.SharedPreferencesSettings
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.dsl.module

actual val moduleSettings: Module = module {
    single {
        AppSettings(
            SharedPreferencesSettings.Factory(androidContext())
                .create(name = SETTINGS_NAME)
        )
    }
}

private const val SETTINGS_NAME = "shopkmp_settings"
