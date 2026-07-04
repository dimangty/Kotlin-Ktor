package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.common.UiEvent

sealed interface ProductDetailsUiEvent : UiEvent {
    data object OnBackClicked : ProductDetailsUiEvent
    data object OnQuantityDecreaseClicked : ProductDetailsUiEvent
    data object OnQuantityIncreaseClicked : ProductDetailsUiEvent
    data object OnAddToCartClicked : ProductDetailsUiEvent
}
