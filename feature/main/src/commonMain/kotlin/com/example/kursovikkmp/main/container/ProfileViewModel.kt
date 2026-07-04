package com.example.kursovikkmp.main.container

import androidx.lifecycle.viewModelScope
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.mvvm.BaseViewModel
import com.example.kursovikkmp.navigation.NavigationAction
import kotlinx.coroutines.launch

class ProfileViewModel(
    private val authService: AuthService,
) : BaseViewModel<ProfileUiEvent, ProfileState>(ProfileState()) {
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
            ProfileUiEvent.OnChangePinClicked -> navigate(NavigationAction.NavigateToChangePin)
            ProfileUiEvent.OnDevicesClicked -> onContainerUiEvent(MainContainerUiEvent.OnDevicesClicked)
            ProfileUiEvent.OnLogoutClicked -> {
                viewModelScope.launch {
                    authService.logout()
                    replaceRoot(NavigationAction.NavigateToLogin)
                }
            }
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
        actionsState = actionsState.copy(
            actions = actionsState.actions.map { action ->
                if (action.title == "Сменить PIN-код") {
                    action.copy(
                        cardState = action.cardState.copy(
                            onClick = { onUiEvent(ProfileUiEvent.OnChangePinClicked) },
                        ),
                    )
                } else {
                    if (action.title == "Мои устройства") {
                        action.copy(
                            cardState = action.cardState.copy(
                                onClick = { onUiEvent(ProfileUiEvent.OnDevicesClicked) },
                            ),
                        )
                    } else {
                        action
                    }
                }
            },
        ),
        logoutButtonState = logoutButtonState.copy(
            onClick = { onUiEvent(ProfileUiEvent.OnLogoutClicked) },
        ),
    )
}
