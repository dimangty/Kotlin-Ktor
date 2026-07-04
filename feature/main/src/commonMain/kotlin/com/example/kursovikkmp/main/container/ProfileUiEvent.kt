package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.common.UiEvent

sealed interface ProfileUiEvent : UiEvent {
    data object OnEditProfileClicked : ProfileUiEvent
    data object OnOrderHistoryClicked : ProfileUiEvent
    data object OnChangePinClicked : ProfileUiEvent
    data object OnDevicesClicked : ProfileUiEvent
    data object OnLogoutClicked : ProfileUiEvent
}
