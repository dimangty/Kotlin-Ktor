package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.common.UiEvent

sealed interface HomeUiEvent : UiEvent {
    data class OnSearchChanged(val value: String) : HomeUiEvent
    data class OnCategorySelected(val value: String) : HomeUiEvent
    data class OnProductSelected(val productId: String) : HomeUiEvent
    data object OnCatalogClicked : HomeUiEvent
    data object OnProfileClicked : HomeUiEvent
}
