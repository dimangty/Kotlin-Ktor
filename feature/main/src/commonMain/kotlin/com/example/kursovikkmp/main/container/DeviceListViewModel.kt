package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.BaseViewModel

class DeviceListViewModel : BaseViewModel<DeviceListUiEvent, DeviceListState>(DeviceListState()) {
    private var onContainerUiEvent: (MainContainerUiEvent) -> Unit = {}

    fun bind(
        containerState: MainContainerState,
        onContainerUiEvent: (MainContainerUiEvent) -> Unit,
    ) {
        this.onContainerUiEvent = onContainerUiEvent
        updateState {
            copy(contentState = containerState.toDeviceListContentState().withDeviceListCallbacks())
        }
    }

    override fun processUiEvent(event: DeviceListUiEvent) {
        when (event) {
            DeviceListUiEvent.OnBackClicked -> onContainerUiEvent(MainContainerUiEvent.OnDevicesBackClicked)
        }
    }

    private fun com.example.kursovikkmp.uikit.component.shop.EpsDeviceListContentState.withDeviceListCallbacks() = copy(
        headerState = headerState.copy(
            backButtonState = headerState.backButtonState?.copy(
                onClick = { onUiEvent(DeviceListUiEvent.OnBackClicked) },
            ),
        ),
    )
}
