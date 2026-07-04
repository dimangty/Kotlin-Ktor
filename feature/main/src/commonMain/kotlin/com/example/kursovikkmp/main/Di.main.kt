package com.example.kursovikkmp.main

import com.example.kursovikkmp.home.data.moduleHomeData
import com.example.kursovikkmp.home.domain.moduleHomeDomain
import com.example.kursovikkmp.main.container.CartViewModel
import com.example.kursovikkmp.main.container.CatalogViewModel
import com.example.kursovikkmp.main.container.DeviceListViewModel
import com.example.kursovikkmp.main.container.EditProfileViewModel
import com.example.kursovikkmp.main.container.HomeViewModel
import com.example.kursovikkmp.main.container.MainContainerScreen
import com.example.kursovikkmp.main.container.MainContainerViewModel
import com.example.kursovikkmp.main.container.OrderHistoryViewModel
import com.example.kursovikkmp.main.container.ProductDetailsViewModel
import com.example.kursovikkmp.main.container.ProfileViewModel
import com.example.kursovikkmp.navigation.NavigationAction
import com.example.kursovikkmp.profile.data.moduleProfileData
import com.example.kursovikkmp.profile.domain.moduleProfileDomain
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module
import org.koin.dsl.navigation3.navigation

val moduleMain = module {
    viewModelOf(::MainViewModel)
    viewModelOf(::MainContainerViewModel)
    viewModelOf(::HomeViewModel)
    viewModelOf(::CatalogViewModel)
    viewModelOf(::CartViewModel)
    viewModelOf(::DeviceListViewModel)
    viewModelOf(::ProductDetailsViewModel)
    viewModelOf(::ProfileViewModel)
    viewModelOf(::EditProfileViewModel)
    viewModelOf(::OrderHistoryViewModel)

    navigation<NavigationAction.NavigateToMain> { MainContainerScreen() }

    includes(
        com.example.kursovikkmp.auth.ui.moduleAuth,
        moduleHomeData,
        moduleHomeDomain,
        moduleProfileData,
        moduleProfileDomain,
    )
}
