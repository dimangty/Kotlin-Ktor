package com.example.kursovikkmp.main.container

import androidx.compose.ui.graphics.Color
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.card.EpsCardState
import com.example.kursovikkmp.uikit.component.chip.EpsChipState
import com.example.kursovikkmp.uikit.component.divider.EpsDividerState
import com.example.kursovikkmp.uikit.component.imageplaceholder.EpsImagePlaceholderState
import com.example.kursovikkmp.uikit.component.navigationbar.EpsNavigationItemState
import com.example.kursovikkmp.uikit.component.quantity.EpsQuantityStepperState
import com.example.kursovikkmp.uikit.component.screen.EpsScreenSurfaceState
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextFieldState

enum class MainTab {
    Home,
    Catalog,
    Cart,
    Profile,
}

data class MainContainerState(
    val selectedTab: MainTab = MainTab.Home,
    val selectedProductId: String? = null,
    val isEditingProfile: Boolean = false,
    val isOrderHistoryOpen: Boolean = false,
    val isDevicesOpen: Boolean = false,
    val catalogQuery: String = "",
    val selectedCategory: String = "Все",
    val cart: Map<String, Int> = emptyMap(),
    val detailsQuantity: Int = 1,
    val checkoutCity: String = "",
    val checkoutStreet: String = "",
    val checkoutHouse: String = "",
    val checkoutApartment: String = "",
    val paymentMethod: String = "Карта",
    val profileName: String = "",
    val profileEmail: String = "",
    val profilePhone: String = "",
    val profileAddress: String = "",
    val editProfileName: String = "",
    val editProfilePhone: String = "",
    val editProfileAddress: String = "",
    val createdOrder: OrderUiState? = null,
    val screenSurfaceState: EpsScreenSurfaceState = EpsScreenSurfaceState(),
    val navigationItems: List<EpsNavigationItemState> = emptyList(),
    val homeSearchState: EpsTextFieldState = EpsTextFieldState(),
    val homeProfileButtonState: EpsButtonState = EpsButtonState(),
    val homeCatalogButtonState: EpsButtonState = EpsButtonState(),
    val homeCategoryStates: List<EpsChipState> = emptyList(),
    val popularProducts: List<ProductUiState> = emptyList(),
    val catalogSearchState: EpsTextFieldState = EpsTextFieldState(),
    val catalogCategoryStates: List<EpsChipState> = emptyList(),
    val catalogProducts: List<ProductUiState> = emptyList(),
    val catalogPage: Int = 0,
    val catalogTotalPages: Int = 0,
    val catalogIsLoadingMore: Boolean = false,
    val selectedProduct: ProductUiState? = null,
    val detailsBackButtonState: EpsButtonState = EpsButtonState(),
    val detailsQuantityStepperState: EpsQuantityStepperState = EpsQuantityStepperState(
        value = 1,
        onDecrease = {},
        onIncrease = {},
    ),
    val addToCartButtonState: EpsButtonState = EpsButtonState(),
    val cartItems: List<CartItemUiState> = emptyList(),
    val emptyCartCardState: EpsCardState = EpsCardState(),
    val cartDividerState: EpsDividerState = EpsDividerState(),
    val cartTotalText: String = "0 RUB",
    val cartCityTextFieldState: EpsTextFieldState = EpsTextFieldState(),
    val cartStreetTextFieldState: EpsTextFieldState = EpsTextFieldState(),
    val cartHouseTextFieldState: EpsTextFieldState = EpsTextFieldState(),
    val cartApartmentTextFieldState: EpsTextFieldState = EpsTextFieldState(),
    val paymentButtonStates: List<EpsButtonState> = emptyList(),
    val checkoutButtonState: EpsButtonState = EpsButtonState(),
    val checkoutStatusMessage: String? = null,
    val profileEditButtonState: EpsButtonState = EpsButtonState(),
    val profileLogoutButtonState: EpsButtonState = EpsButtonState(),
    val orderHistoryButtonState: EpsButtonState = EpsButtonState(),
    val orderHistoryBackButtonState: EpsButtonState = EpsButtonState(),
    val orders: List<OrderUiState> = emptyList(),
    val ordersPage: Int = 0,
    val ordersTotalPages: Int = 0,
    val ordersIsLoadingMore: Boolean = false,
    val devicesBackButtonState: EpsButtonState = EpsButtonState(),
    val devices: List<DeviceUiState> = emptyList(),
    val homeError: String? = null,
    val catalogError: String? = null,
    val cartError: String? = null,
    val emptyDevicesCardState: EpsCardState = EpsCardState(),
    val profileActionCardState: EpsCardState = EpsCardState(),
    val changePinActionCardState: EpsCardState = EpsCardState(),
    val devicesActionCardState: EpsCardState = EpsCardState(),
    val notificationsActionCardState: EpsCardState = EpsCardState(),
    val orderCardState: EpsCardState = EpsCardState(),
    val editBackButtonState: EpsButtonState = EpsButtonState(),
    val editNameTextFieldState: EpsTextFieldState = EpsTextFieldState(),
    val editPhoneTextFieldState: EpsTextFieldState = EpsTextFieldState(),
    val editEmailTextFieldState: EpsTextFieldState = EpsTextFieldState(),
    val editAddressTextFieldState: EpsTextFieldState = EpsTextFieldState(),
    val editSaveButtonState: EpsButtonState = EpsButtonState(),
)

data class ProductUiState(
    val id: String,
    val name: String,
    val category: String,
    val description: String,
    val price: String,
    val priceText: String,
    val stock: Int,
    val rating: Double,
    val reviews: Int,
    val imageUrl: String?,
    val imageState: EpsImagePlaceholderState,
    val cardState: EpsCardState,
)

data class CartItemUiState(
    val product: ProductUiState,
    val quantity: Int,
    val cardState: EpsCardState,
    val quantityStepperState: EpsQuantityStepperState,
)

data class OrderUiState(
    val number: Int,
    val status: String,
    val total: String,
    val deliveryAddress: String,
    val paymentMethod: String,
    val color: Color,
)

data class DeviceUiState(
    val id: String,
    val name: String,
    val lastUsedText: String,
    val isCurrent: Boolean,
    val cardState: EpsCardState,
    val revokeButtonState: EpsButtonState,
)
