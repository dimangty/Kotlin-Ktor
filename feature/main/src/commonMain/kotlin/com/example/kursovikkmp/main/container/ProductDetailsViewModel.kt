package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.BaseViewModel

class ProductDetailsViewModel : BaseViewModel<ProductDetailsUiEvent, ProductDetailsState>(ProductDetailsState()) {
    private var onContainerUiEvent: (MainContainerUiEvent) -> Unit = {}

    fun bind(
        containerState: MainContainerState,
        onContainerUiEvent: (MainContainerUiEvent) -> Unit,
    ) {
        this.onContainerUiEvent = onContainerUiEvent
        updateState {
            copy(contentState = containerState.toProductDetailsContentState()?.withProductDetailsCallbacks())
        }
    }

    override fun processUiEvent(event: ProductDetailsUiEvent) {
        when (event) {
            ProductDetailsUiEvent.OnBackClicked -> onContainerUiEvent(MainContainerUiEvent.OnDetailsBackClicked)
            ProductDetailsUiEvent.OnQuantityDecreaseClicked -> onContainerUiEvent(
                MainContainerUiEvent.OnDetailsQuantityDecreaseClicked,
            )
            ProductDetailsUiEvent.OnQuantityIncreaseClicked -> onContainerUiEvent(
                MainContainerUiEvent.OnDetailsQuantityIncreaseClicked,
            )
            ProductDetailsUiEvent.OnAddToCartClicked -> onContainerUiEvent(MainContainerUiEvent.OnAddToCartClicked)
        }
    }

    private fun com.example.kursovikkmp.uikit.component.shop.EpsProductDetailsContentState.withProductDetailsCallbacks() = copy(
        headerState = headerState.copy(
            backButtonState = headerState.backButtonState?.copy(
                onClick = { onUiEvent(ProductDetailsUiEvent.OnBackClicked) },
            ),
        ),
        detailsState = detailsState.copy(
            quantityStepperState = detailsState.quantityStepperState.copy(
                onDecrease = { onUiEvent(ProductDetailsUiEvent.OnQuantityDecreaseClicked) },
                onIncrease = { onUiEvent(ProductDetailsUiEvent.OnQuantityIncreaseClicked) },
            ),
        ),
        addToCartButtonState = addToCartButtonState.copy(
            onClick = { onUiEvent(ProductDetailsUiEvent.OnAddToCartClicked) },
        ),
    )
}
