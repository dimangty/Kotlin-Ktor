package com.example.kursovikkmp

import com.example.kursovikkmp.common.moduleCommon
import com.example.kursovikkmp.di.moduleNetwork
import com.example.kursovikkmp.main.moduleMain
import com.example.kursovikkmp.mvvm.moduleMvvm
import com.example.kursovikkmp.navigation.moduleNavigation
import com.example.kursovikkmp.settings.moduleSettings
import com.example.kursovikkmp.uikit.moduleUiKit
import org.koin.core.module.Module

val appModules get() = listOf(
    moduleCommon,
    moduleUiKit,
    moduleNetwork,
    moduleSettings,
    moduleMvvm,
    moduleNavigation,
    moduleMain,
    platformModule,
)

internal expect val platformModule: Module
