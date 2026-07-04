package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.BaseViewModel

class OrderHistoryViewModel : BaseViewModel<OrderHistoryUiEvent, OrderHistoryState>(OrderHistoryState()) {
    private var onContainerUiEvent: (MainContainerUiEvent) -> Unit = {}

    fun bind(
        containerState: MainContainerState,
        onContainerUiEvent: (MainContainerUiEvent) -> Unit,
    ) {
        this.onContainerUiEvent = onContainerUiEvent
        updateState {
            copy(contentState = containerState.toOrderHistoryContentState().withOrderHistoryCallbacks())
        }
    }

    override fun processUiEvent(event: OrderHistoryUiEvent) {
        when (event) {
            OrderHistoryUiEvent.OnBackClicked -> onContainerUiEvent(MainContainerUiEvent.OnOrderHistoryBackClicked)
        }
    }

    private fun com.example.kursovikkmp.uikit.component.shop.EpsOrderHistoryContentState.withOrderHistoryCallbacks() = copy(
        headerState = headerState.copy(
            backButtonState = headerState.backButtonState?.copy(
                onClick = { onUiEvent(OrderHistoryUiEvent.OnBackClicked) },
            ),
        ),
    )
}
