package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.common.UiEvent

sealed interface DeviceListUiEvent : UiEvent {
    data object OnBackClicked : DeviceListUiEvent
}
