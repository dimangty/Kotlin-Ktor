package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.common.UiEvent

sealed interface CatalogUiEvent : UiEvent {
    data class OnQueryChanged(val value: String) : CatalogUiEvent
    data class OnCategorySelected(val value: String) : CatalogUiEvent
    data class OnProductSelected(val productId: String) : CatalogUiEvent
}
