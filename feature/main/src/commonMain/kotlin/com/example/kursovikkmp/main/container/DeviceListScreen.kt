package com.example.kursovikkmp.main.container

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.kursovikkmp.uikit.component.shop.EpsDeviceListContentState
import com.example.kursovikkmp.uikit.component.shop.EpsDeviceRow
import com.example.kursovikkmp.uikit.component.shop.EpsEmptyState
import com.example.kursovikkmp.uikit.component.shop.EpsScreenHeader
import org.koin.compose.viewmodel.koinViewModel

@Composable
internal fun DeviceListScreen(
    containerState: MainContainerState,
    onContainerUiEvent: (MainContainerUiEvent) -> Unit,
) {
    val viewModel = koinViewModel<DeviceListViewModel>()
    LaunchedEffect(containerState) {
        viewModel.bind(containerState, onContainerUiEvent)
    }
    val state by viewModel.stateFlow.collectAsState()
    val contentState = state.state.contentState ?: return

    DeviceListView(contentState)
}

@Composable
private fun DeviceListView(state: EpsDeviceListContentState) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { EpsScreenHeader(state.headerState) }
        if (state.devices.isEmpty()) {
            item {
                EpsEmptyState(
                    title = state.emptyState.title,
                    subtitle = state.emptyState.subtitle,
                    cardState = state.emptyState.cardState,
                )
            }
        } else {
            items(state.devices) { deviceState ->
                EpsDeviceRow(deviceState)
            }
        }
    }
}
