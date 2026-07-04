package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.common.UiEvent

sealed interface OrderHistoryUiEvent : UiEvent {
    data object OnBackClicked : OrderHistoryUiEvent
}
