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
import com.example.kursovikkmp.uikit.component.shop.EpsProfileContentState
import com.example.kursovikkmp.uikit.component.shop.EpsProfileActions
import com.example.kursovikkmp.uikit.component.shop.EpsProfileField
import com.example.kursovikkmp.uikit.component.shop.EpsProfileHeader
import com.example.kursovikkmp.uikit.component.shop.EpsScreenHeader
import org.koin.compose.viewmodel.koinViewModel

@Composable
internal fun ProfileScreen(
    containerState: MainContainerState,
    onContainerUiEvent: (MainContainerUiEvent) -> Unit,
) {
    val viewModel = koinViewModel<ProfileViewModel>()
    LaunchedEffect(containerState) {
        viewModel.bind(containerState, onContainerUiEvent)
    }
    val state by viewModel.stateFlow.collectAsState()
    val contentState = state.state.contentState ?: return

    ProfileView(contentState)
}

@Composable
private fun ProfileView(state: EpsProfileContentState) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item { EpsScreenHeader(state.headerState) }
        item { EpsProfileHeader(state.profileHeaderState) }
        item { EpsProfileField(state.phoneFieldState) }
        item { EpsProfileField(state.addressFieldState) }
        item { EpsButton(state.orderHistoryButtonState, modifier = Modifier.fillMaxWidth()) }
        item { EpsProfileActions(state.actionsState) }
        item { EpsButton(state.logoutButtonState, modifier = Modifier.fillMaxWidth()) }
    }
}
