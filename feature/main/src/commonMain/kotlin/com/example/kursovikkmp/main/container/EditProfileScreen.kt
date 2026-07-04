package com.example.kursovikkmp.main.container

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButton
import com.example.kursovikkmp.uikit.component.shop.EpsEditAvatar
import com.example.kursovikkmp.uikit.component.shop.EpsEditProfileContentState
import com.example.kursovikkmp.uikit.component.shop.EpsProfileFormFields
import com.example.kursovikkmp.uikit.component.shop.EpsScreenHeader
import org.koin.compose.viewmodel.koinViewModel

@Composable
internal fun EditProfileScreen(
    containerState: MainContainerState,
    onContainerUiEvent: (MainContainerUiEvent) -> Unit,
) {
    val viewModel = koinViewModel<EditProfileViewModel>()
    LaunchedEffect(containerState) {
        viewModel.bind(containerState, onContainerUiEvent)
    }
    val state by viewModel.stateFlow.collectAsState()
    val contentState = state.state.contentState ?: return

    EditProfileView(contentState)
}

@Composable
private fun EditProfileView(state: EpsEditProfileContentState) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item { EpsScreenHeader(state.headerState) }
        item { EpsEditAvatar(state.avatarState) }
        item {
            EpsProfileFormFields(
                nameTextFieldState = state.nameTextFieldState,
                phoneTextFieldState = state.phoneTextFieldState,
                emailTextFieldState = state.emailTextFieldState,
                addressTextFieldState = state.addressTextFieldState,
            )
        }
        item {
            EpsButton(
                state = state.saveButtonState,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
