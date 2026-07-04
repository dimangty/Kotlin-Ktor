package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.BaseViewModel

class ProfileViewModel : BaseViewModel<ProfileUiEvent, ProfileState>(ProfileState()) {
    private var onContainerUiEvent: (MainContainerUiEvent) -> Unit = {}

    fun bind(
        containerState: MainContainerState,
        onContainerUiEvent: (MainContainerUiEvent) -> Unit,
    ) {
        this.onContainerUiEvent = onContainerUiEvent
        updateState {
            copy(contentState = containerState.toProfileContentState().withProfileCallbacks())
        }
    }

    override fun processUiEvent(event: ProfileUiEvent) {
        when (event) {
            ProfileUiEvent.OnEditProfileClicked -> onContainerUiEvent(MainContainerUiEvent.OnEditProfileClicked)
            ProfileUiEvent.OnOrderHistoryClicked -> onContainerUiEvent(MainContainerUiEvent.OnOrderHistoryClicked)
            ProfileUiEvent.OnLogoutClicked -> Unit
        }
    }

    private fun com.example.kursovikkmp.uikit.component.shop.EpsProfileContentState.withProfileCallbacks() = copy(
        headerState = headerState.copy(
            actionButtonState = headerState.actionButtonState?.copy(
                onClick = { onUiEvent(ProfileUiEvent.OnEditProfileClicked) },
            ),
        ),
        orderHistoryButtonState = orderHistoryButtonState.copy(
            onClick = { onUiEvent(ProfileUiEvent.OnOrderHistoryClicked) },
        ),
        logoutButtonState = logoutButtonState.copy(
            onClick = { onUiEvent(ProfileUiEvent.OnLogoutClicked) },
        ),
    )
}
