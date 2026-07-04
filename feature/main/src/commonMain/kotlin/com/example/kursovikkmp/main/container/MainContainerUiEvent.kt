package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.common.UiEvent

sealed interface MainContainerUiEvent : UiEvent {
    data class OnTabSelected(val tab: MainTab) : MainContainerUiEvent
    data class OnProductSelected(val productId: String) : MainContainerUiEvent
    data object OnDetailsBackClicked : MainContainerUiEvent
    data object OnDetailsQuantityDecreaseClicked : MainContainerUiEvent
    data object OnDetailsQuantityIncreaseClicked : MainContainerUiEvent
    data object OnAddToCartClicked : MainContainerUiEvent
    data class OnHomeSearchChanged(val value: String) : MainContainerUiEvent
    data class OnCatalogQueryChanged(val value: String) : MainContainerUiEvent
    data class OnCategorySelected(val value: String) : MainContainerUiEvent
    data class OnCartQuantityChanged(val productId: String, val quantity: Int) : MainContainerUiEvent
    data class OnCheckoutAddressChanged(val value: String) : MainContainerUiEvent
    data class OnPaymentMethodSelected(val value: String) : MainContainerUiEvent
    data object OnCheckoutClicked : MainContainerUiEvent
    data object OnEditProfileClicked : MainContainerUiEvent
    data object OnEditProfileBackClicked : MainContainerUiEvent
    data object OnOrderHistoryClicked : MainContainerUiEvent
    data object OnOrderHistoryBackClicked : MainContainerUiEvent
    data object OnDevicesClicked : MainContainerUiEvent
    data object OnDevicesBackClicked : MainContainerUiEvent
    data object OnChangePinClicked : MainContainerUiEvent
    data class OnDeviceRevokeClicked(val deviceId: String) : MainContainerUiEvent
    data class OnEditProfileNameChanged(val value: String) : MainContainerUiEvent
    data class OnEditProfilePhoneChanged(val value: String) : MainContainerUiEvent
    data class OnEditProfileAddressChanged(val value: String) : MainContainerUiEvent
    data object OnSaveProfileClicked : MainContainerUiEvent
    data object OnLogoutClicked : MainContainerUiEvent
}
