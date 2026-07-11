package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.common.UiEvent

sealed interface CartUiEvent : UiEvent {
    data class OnProductSelected(val productId: String) : CartUiEvent
    data class OnQuantityChanged(val productId: String, val quantity: Int) : CartUiEvent
    data class OnCheckoutCityChanged(val value: String) : CartUiEvent
    data class OnCheckoutStreetChanged(val value: String) : CartUiEvent
    data class OnCheckoutHouseChanged(val value: String) : CartUiEvent
    data class OnCheckoutApartmentChanged(val value: String) : CartUiEvent
    data class OnPaymentMethodSelected(val value: String) : CartUiEvent
    data object OnCheckoutClicked : CartUiEvent
}
