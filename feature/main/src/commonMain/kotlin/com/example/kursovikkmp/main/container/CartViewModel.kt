package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.home.domain.ShopCartItem
import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.mvvm.BaseViewModel

class CartViewModel(
    private val shopRepository: ShopRepository,
) : BaseViewModel<CartUiEvent, CartState>(CartState()) {
    private var onContainerUiEvent: (MainContainerUiEvent) -> Unit = {}

    suspend fun loadCartData(): Pair<List<ShopCartItem>, String?>? {
        return shopRepository.getCartItems()
    }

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
            is CartUiEvent.OnCheckoutCityChanged -> onContainerUiEvent(
                MainContainerUiEvent.OnCheckoutCityChanged(event.value),
            )
            is CartUiEvent.OnCheckoutStreetChanged -> onContainerUiEvent(
                MainContainerUiEvent.OnCheckoutStreetChanged(event.value),
            )
            is CartUiEvent.OnCheckoutHouseChanged -> onContainerUiEvent(
                MainContainerUiEvent.OnCheckoutHouseChanged(event.value),
            )
            is CartUiEvent.OnCheckoutApartmentChanged -> onContainerUiEvent(
                MainContainerUiEvent.OnCheckoutApartmentChanged(event.value),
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
        cityTextFieldState = cityTextFieldState.copy(
            onValueChange = { onUiEvent(CartUiEvent.OnCheckoutCityChanged(it)) },
        ),
        streetTextFieldState = streetTextFieldState.copy(
            onValueChange = { onUiEvent(CartUiEvent.OnCheckoutStreetChanged(it)) },
        ),
        houseTextFieldState = houseTextFieldState.copy(
            onValueChange = { onUiEvent(CartUiEvent.OnCheckoutHouseChanged(it)) },
        ),
        apartmentTextFieldState = apartmentTextFieldState.copy(
            onValueChange = { onUiEvent(CartUiEvent.OnCheckoutApartmentChanged(it)) },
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
