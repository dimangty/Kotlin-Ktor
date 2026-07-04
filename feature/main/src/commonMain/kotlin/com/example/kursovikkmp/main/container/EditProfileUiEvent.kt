package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.common.UiEvent

sealed interface EditProfileUiEvent : UiEvent {
    data object OnBackClicked : EditProfileUiEvent
    data class OnNameChanged(val value: String) : EditProfileUiEvent
    data class OnPhoneChanged(val value: String) : EditProfileUiEvent
    data class OnAddressChanged(val value: String) : EditProfileUiEvent
    data object OnSaveClicked : EditProfileUiEvent
}
