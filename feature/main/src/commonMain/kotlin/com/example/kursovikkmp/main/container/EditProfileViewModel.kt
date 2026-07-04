package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.BaseViewModel

class EditProfileViewModel : BaseViewModel<EditProfileUiEvent, EditProfileState>(EditProfileState()) {
    private var onContainerUiEvent: (MainContainerUiEvent) -> Unit = {}

    fun bind(
        containerState: MainContainerState,
        onContainerUiEvent: (MainContainerUiEvent) -> Unit,
    ) {
        this.onContainerUiEvent = onContainerUiEvent
        updateState {
            copy(contentState = containerState.toEditProfileContentState().withEditProfileCallbacks())
        }
    }

    override fun processUiEvent(event: EditProfileUiEvent) {
        when (event) {
            EditProfileUiEvent.OnBackClicked -> onContainerUiEvent(MainContainerUiEvent.OnEditProfileBackClicked)
            is EditProfileUiEvent.OnNameChanged -> onContainerUiEvent(
                MainContainerUiEvent.OnEditProfileNameChanged(event.value),
            )
            is EditProfileUiEvent.OnPhoneChanged -> onContainerUiEvent(
                MainContainerUiEvent.OnEditProfilePhoneChanged(event.value),
            )
            is EditProfileUiEvent.OnAddressChanged -> onContainerUiEvent(
                MainContainerUiEvent.OnEditProfileAddressChanged(event.value),
            )
            EditProfileUiEvent.OnSaveClicked -> onContainerUiEvent(MainContainerUiEvent.OnSaveProfileClicked)
        }
    }

    private fun com.example.kursovikkmp.uikit.component.shop.EpsEditProfileContentState.withEditProfileCallbacks() = copy(
        headerState = headerState.copy(
            backButtonState = headerState.backButtonState?.copy(
                onClick = { onUiEvent(EditProfileUiEvent.OnBackClicked) },
            ),
        ),
        nameTextFieldState = nameTextFieldState.copy(
            onValueChange = { onUiEvent(EditProfileUiEvent.OnNameChanged(it)) },
        ),
        phoneTextFieldState = phoneTextFieldState.copy(
            onValueChange = { onUiEvent(EditProfileUiEvent.OnPhoneChanged(it)) },
        ),
        addressTextFieldState = addressTextFieldState.copy(
            onValueChange = { onUiEvent(EditProfileUiEvent.OnAddressChanged(it)) },
        ),
        saveButtonState = saveButtonState.copy(
            onClick = { onUiEvent(EditProfileUiEvent.OnSaveClicked) },
        ),
    )
}
