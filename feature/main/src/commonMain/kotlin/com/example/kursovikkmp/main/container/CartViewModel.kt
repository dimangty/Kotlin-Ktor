package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.mvvm.BaseViewModel

class CartViewModel : BaseViewModel<CartUiEvent, CartState>(CartState()) {
    private var onContainerUiEvent: (MainContainerUiEvent) -> Unit = {}

    fun bind(
        containerState: MainContainerState,
        onContainerUiEvent: (MainContainerUiEvent) -> Unit,
    ) {
        this.onContainerUiEvent = onContainerUiEvent
        updateState {
            copy(contentState = containerState.toCartContentState().withCartCallbacks(containerState))
        }
    }

    override fun processUiEvent(event: CartUiEvent) {
        when (event) {
            is CartUiEvent.OnProductSelected -> onContainerUiEvent(MainContainerUiEvent.OnProductSelected(event.productId))
            is CartUiEvent.OnQuantityChanged -> onContainerUiEvent(
                MainContainerUiEvent.OnCartQuantityChanged(event.productId, event.quantity),
            )
            is CartUiEvent.OnCheckoutAddressChanged -> onContainerUiEvent(
                MainContainerUiEvent.OnCheckoutAddressChanged(event.value),
            )
            is CartUiEvent.OnPaymentMethodSelected -> onContainerUiEvent(
                MainContainerUiEvent.OnPaymentMethodSelected(event.value),
            )
            CartUiEvent.OnCheckoutClicked -> onContainerUiEvent(MainContainerUiEvent.OnCheckoutClicked)
        }
    }

    private fun com.example.kursovikkmp.uikit.component.shop.EpsCartContentState.withCartCallbacks(
        containerState: MainContainerState,
    ) = copy(
        items = containerState.cartItems.map { item ->
            item.toCartItemState().copy(
                cardState = item.cardState.copy(
                    onClick = { onUiEvent(CartUiEvent.OnProductSelected(item.product.id)) },
                ),
                quantityStepperState = item.quantityStepperState.copy(
                    onDecrease = {
                        onUiEvent(CartUiEvent.OnQuantityChanged(item.product.id, item.quantity - 1))
                    },
                    onIncrease = {
                        onUiEvent(CartUiEvent.OnQuantityChanged(item.product.id, item.quantity + 1))
                    },
                ),
            )
        },
        addressTextFieldState = addressTextFieldState.copy(
            onValueChange = { onUiEvent(CartUiEvent.OnCheckoutAddressChanged(it)) },
        ),
        paymentSelectorState = paymentSelectorState.copy(
            buttonStates = paymentSelectorState.buttonStates.map { buttonState ->
                buttonState.copy(
                    onClick = { onUiEvent(CartUiEvent.OnPaymentMethodSelected(buttonState.text)) },
                )
            },
        ),
        checkoutButtonState = checkoutButtonState.copy(
            onClick = { onUiEvent(CartUiEvent.OnCheckoutClicked) },
        ),
    )
}
