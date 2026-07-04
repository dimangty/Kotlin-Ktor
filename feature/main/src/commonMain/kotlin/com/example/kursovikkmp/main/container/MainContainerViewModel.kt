package com.example.kursovikkmp.main.container

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.home.domain.ShopOrder
import com.example.kursovikkmp.home.domain.ShopOrderStatus
import com.example.kursovikkmp.home.domain.ShopPaymentMethod
import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.mvvm.BaseViewModel
import com.example.kursovikkmp.profile.domain.ProfileRepository
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonType
import com.example.kursovikkmp.uikit.component.card.EpsCardState
import com.example.kursovikkmp.uikit.component.chip.EpsChipState
import com.example.kursovikkmp.uikit.component.divider.EpsDividerState
import com.example.kursovikkmp.uikit.component.imageplaceholder.EpsImagePlaceholderState
import com.example.kursovikkmp.uikit.component.navigationbar.EpsNavigationItemState
import com.example.kursovikkmp.uikit.component.quantity.EpsQuantityStepperState
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextFieldState
import com.example.kursovikkmp.uikit.component.topbar.EpsTopBarState

class MainContainerViewModel(
    private val authService: AuthService,
    private val shopRepository: ShopRepository,
    private val profileRepository: ProfileRepository,
) :
    BaseViewModel<MainContainerUiEvent, MainContainerState>(MainContainerState()) {

    init {
        updateStateSuspend { buildState(this) }
    }

    override fun initTopBarState(): suspend EpsTopBarState.() -> EpsTopBarState = {
        copy(showBackButton = false)
    }

    override fun processUiEvent(event: MainContainerUiEvent) {
        when (event) {
            is MainContainerUiEvent.OnTabSelected -> updateStateSuspend {
                buildState(copy(selectedTab = event.tab, selectedProductId = null, isEditingProfile = false, isOrderHistoryOpen = false, isDevicesOpen = false))
            }
            is MainContainerUiEvent.OnProductSelected -> updateStateSuspend {
                buildState(copy(selectedProductId = event.productId, detailsQuantity = 1))
            }
            MainContainerUiEvent.OnDetailsBackClicked -> updateStateSuspend {
                buildState(copy(selectedProductId = null))
            }
            MainContainerUiEvent.OnDetailsQuantityDecreaseClicked -> updateStateSuspend {
                buildState(copy(detailsQuantity = (detailsQuantity - 1).coerceAtLeast(1)))
            }
            MainContainerUiEvent.OnDetailsQuantityIncreaseClicked -> updateStateSuspend {
                val stock = shopRepository.getProduct(selectedProductId.orEmpty())?.stock ?: detailsQuantity
                buildState(copy(detailsQuantity = (detailsQuantity + 1).coerceAtMost(stock)))
            }
            MainContainerUiEvent.OnAddToCartClicked -> updateStateSuspend {
                val productId = selectedProductId ?: return@updateStateSuspend this
                val added = shopRepository.addToCart(productId = productId, quantity = detailsQuantity)
                if (added) {
                    buildState(
                        copy(
                            selectedProductId = null,
                            selectedTab = MainTab.Cart,
                            detailsQuantity = 1,
                            checkoutStatusMessage = null,
                        ),
                    )
                } else {
                    buildState(copy(checkoutStatusMessage = "Не удалось добавить товар в корзину"))
                }
            }
            is MainContainerUiEvent.OnHomeSearchChanged -> updateStateSuspend {
                buildState(copy(catalogQuery = event.value, selectedTab = MainTab.Catalog, checkoutStatusMessage = null))
            }
            is MainContainerUiEvent.OnCatalogQueryChanged -> updateStateSuspend {
                buildState(copy(catalogQuery = event.value, checkoutStatusMessage = null))
            }
            is MainContainerUiEvent.OnCategorySelected -> updateStateSuspend {
                buildState(copy(selectedCategory = event.value, selectedTab = MainTab.Catalog))
            }
            is MainContainerUiEvent.OnCartQuantityChanged -> updateStateSuspend {
                val updated = shopRepository.setCartQuantity(productId = event.productId, quantity = event.quantity)
                buildState(copy(checkoutStatusMessage = if (updated) null else "Не удалось обновить корзину"))
            }
            is MainContainerUiEvent.OnCheckoutAddressChanged -> updateStateSuspend {
                buildState(copy(checkoutAddress = event.value, checkoutStatusMessage = null))
            }
            is MainContainerUiEvent.OnPaymentMethodSelected -> updateStateSuspend {
                buildState(copy(paymentMethod = event.value, checkoutStatusMessage = null))
            }
            MainContainerUiEvent.OnCheckoutClicked -> updateStateSuspend {
                val order = shopRepository.checkout(
                    address = checkoutAddress,
                    paymentMethod = paymentMethod.toPaymentMethod(),
                )
                if (order == null) {
                    buildState(copy(checkoutStatusMessage = "Не удалось оформить заказ"))
                } else {
                    buildState(
                        copy(
                            checkoutStatusMessage = "Заказ #${order.number} создан. Оплата ожидает подтверждения.",
                        ),
                    )
                }
            }
            MainContainerUiEvent.OnEditProfileClicked -> updateStateSuspend {
                val profile = profileRepository.getProfile()
                buildState(
                    copy(
                        isEditingProfile = true,
                        editProfileName = profile.fullName,
                        editProfilePhone = profile.phone,
                        editProfileAddress = profile.defaultAddress,
                    ),
                )
            }
            MainContainerUiEvent.OnEditProfileBackClicked -> updateStateSuspend {
                buildState(copy(isEditingProfile = false))
            }
            MainContainerUiEvent.OnOrderHistoryClicked -> updateStateSuspend {
                buildState(copy(isOrderHistoryOpen = true))
            }
            MainContainerUiEvent.OnOrderHistoryBackClicked -> updateStateSuspend {
                buildState(copy(isOrderHistoryOpen = false))
            }
            MainContainerUiEvent.OnDevicesClicked -> updateStateSuspend {
                buildState(copy(isDevicesOpen = true))
            }
            MainContainerUiEvent.OnDevicesBackClicked -> updateStateSuspend {
                buildState(copy(isDevicesOpen = false))
            }
            MainContainerUiEvent.OnChangePinClicked -> {
                navigate(com.example.kursovikkmp.navigation.NavigationAction.NavigateToChangePin)
            }
            is MainContainerUiEvent.OnDeviceRevokeClicked -> updateStateSuspend {
                authService.revokePinDevice(event.deviceId)
                buildState(this)
            }
            is MainContainerUiEvent.OnEditProfileNameChanged -> updateStateSuspend {
                buildState(copy(editProfileName = event.value))
            }
            is MainContainerUiEvent.OnEditProfilePhoneChanged -> updateStateSuspend {
                buildState(copy(editProfilePhone = event.value))
            }
            is MainContainerUiEvent.OnEditProfileAddressChanged -> updateStateSuspend {
                buildState(copy(editProfileAddress = event.value))
            }
            MainContainerUiEvent.OnSaveProfileClicked -> updateStateSuspend {
                profileRepository.updateProfile(
                    fullName = editProfileName,
                    phone = editProfilePhone,
                    defaultAddress = editProfileAddress,
                )
                buildState(
                    copy(
                        isEditingProfile = false,
                    ),
                )
            }
            MainContainerUiEvent.OnLogoutClicked -> updateStateSuspend {
                authService.logout()
                replaceRoot(com.example.kursovikkmp.navigation.NavigationAction.NavigateToLogin)
                buildState(MainContainerState())
            }
        }
    }

    private suspend fun buildState(source: MainContainerState): MainContainerState {
        val categories = shopRepository.getCategories()
        val selectedCategoryFilter = source.selectedCategory.takeIf { it != ALL_CATEGORY }
        val catalogSourceProducts = shopRepository.getProducts(
            query = source.catalogQuery,
            category = selectedCategoryFilter,
        )
        val productUiStates = shopRepository.getProducts().map { product ->
            product.toUiState(
                cardOnClick = { onUiEvent(MainContainerUiEvent.OnProductSelected(product.id)) },
            )
        }
        val catalogProducts = catalogSourceProducts.map { product ->
            product.toUiState(
                cardOnClick = { onUiEvent(MainContainerUiEvent.OnProductSelected(product.id)) },
            )
        }
        val selectedProduct = productUiStates.firstOrNull { it.id == source.selectedProductId }
        val cartItems = shopRepository.getCartItems().map { item ->
            val product = item.product.toUiState(
                cardOnClick = { onUiEvent(MainContainerUiEvent.OnProductSelected(item.product.id)) },
            )
            CartItemUiState(
                product = product,
                quantity = item.quantity,
                cardState = EpsCardState(),
                quantityStepperState = EpsQuantityStepperState(
                    value = item.quantity,
                    onDecrease = {
                        onUiEvent(MainContainerUiEvent.OnCartQuantityChanged(item.product.id, item.quantity - 1))
                    },
                    onIncrease = {
                        onUiEvent(MainContainerUiEvent.OnCartQuantityChanged(item.product.id, item.quantity + 1))
                    },
                ),
            )
        }
        val cartTotal = cartItems.sumOf { item -> item.product.price * item.quantity }
        val cartQuantities = cartItems.associate { item -> item.product.id to item.quantity }
        val profile = profileRepository.getProfile()
        val devices = authService.getPinDevices().map { device ->
            DeviceUiState(
                id = device.id,
                name = device.name,
                lastUsedText = device.lastUsedText,
                isCurrent = device.isCurrent,
                cardState = EpsCardState(),
                revokeButtonState = EpsButtonState(
                    text = "Отключить PIN",
                    type = EpsButtonType.Secondary,
                    onClick = { onUiEvent(MainContainerUiEvent.OnDeviceRevokeClicked(device.id)) },
                ),
            )
        }

        return source.copy(
            cart = cartQuantities,
            profileName = profile.fullName,
            profileEmail = profile.email,
            profilePhone = profile.phone,
            profileAddress = profile.defaultAddress,
            navigationItems = MainTab.entries.map { tab ->
                EpsNavigationItemState(
                    text = tab.title,
                    selected = source.selectedTab == tab,
                    onClick = { onUiEvent(MainContainerUiEvent.OnTabSelected(tab)) },
                )
            },
            homeSearchState = EpsTextFieldState(
                value = source.catalogQuery,
                label = "Поиск товаров, брендов, категорий...",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnHomeSearchChanged(it)) },
            ),
            homeProfileButtonState = EpsButtonState(
                text = "Профиль",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnTabSelected(MainTab.Profile)) },
            ),
            homeCatalogButtonState = EpsButtonState(
                text = "Каталог",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnTabSelected(MainTab.Catalog)) },
            ),
            homeCategoryStates = categories.map { category ->
                EpsChipState(
                    text = category,
                    onClick = { onUiEvent(MainContainerUiEvent.OnCategorySelected(category)) },
                )
            },
            popularProducts = shopRepository.getPopularProducts(limit = 4).map { product ->
                product.toUiState(
                    cardOnClick = { onUiEvent(MainContainerUiEvent.OnProductSelected(product.id)) },
                )
            },
            catalogSearchState = EpsTextFieldState(
                value = source.catalogQuery,
                label = "Поиск товара",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnCatalogQueryChanged(it)) },
            ),
            catalogCategoryStates = (listOf(ALL_CATEGORY) + categories).map { category ->
                EpsChipState(
                    text = category,
                    selected = source.selectedCategory == category,
                    onClick = { onUiEvent(MainContainerUiEvent.OnCategorySelected(category)) },
                )
            },
            catalogProducts = catalogProducts,
            selectedProduct = selectedProduct,
            detailsBackButtonState = EpsButtonState(
                text = "Назад",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnDetailsBackClicked) },
            ),
            detailsQuantityStepperState = EpsQuantityStepperState(
                value = source.detailsQuantity,
                decreaseEnabled = source.detailsQuantity > 1,
                increaseEnabled = selectedProduct?.let { source.detailsQuantity < it.stock } ?: false,
                onDecrease = { onUiEvent(MainContainerUiEvent.OnDetailsQuantityDecreaseClicked) },
                onIncrease = { onUiEvent(MainContainerUiEvent.OnDetailsQuantityIncreaseClicked) },
            ),
            addToCartButtonState = EpsButtonState(
                text = "Добавить в корзину",
                enabled = selectedProduct != null,
                onClick = { onUiEvent(MainContainerUiEvent.OnAddToCartClicked) },
            ),
            cartItems = cartItems,
            emptyCartCardState = EpsCardState(),
            cartDividerState = EpsDividerState(),
            cartTotalText = formatRub(cartTotal),
            cartAddressTextFieldState = EpsTextFieldState(
                value = source.checkoutAddress,
                label = "Адрес доставки",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnCheckoutAddressChanged(it)) },
            ),
            paymentButtonStates = paymentMethods.map { method ->
                EpsButtonState(
                    text = method,
                    type = if (source.paymentMethod == method) EpsButtonType.Primary else EpsButtonType.Secondary,
                    onClick = { onUiEvent(MainContainerUiEvent.OnPaymentMethodSelected(method)) },
                )
            },
            checkoutButtonState = EpsButtonState(
                text = "Подтвердить заказ",
                enabled = cartItems.isNotEmpty(),
                onClick = { onUiEvent(MainContainerUiEvent.OnCheckoutClicked) },
            ),
            checkoutStatusMessage = source.checkoutStatusMessage,
            profileEditButtonState = EpsButtonState(
                text = "Редактировать",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnEditProfileClicked) },
            ),
            profileLogoutButtonState = EpsButtonState(
                text = "Выйти из аккаунта",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnLogoutClicked) },
            ),
            orderHistoryButtonState = EpsButtonState(
                text = "Мои заказы",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnOrderHistoryClicked) },
            ),
            orderHistoryBackButtonState = EpsButtonState(
                text = "Назад",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnOrderHistoryBackClicked) },
            ),
            orders = shopRepository.getOrders().map { it.toUiState() },
            devicesBackButtonState = EpsButtonState(
                text = "Назад",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnDevicesBackClicked) },
            ),
            devices = devices,
            emptyDevicesCardState = EpsCardState(),
            profileActionCardState = EpsCardState(),
            changePinActionCardState = EpsCardState(
                onClick = { onUiEvent(MainContainerUiEvent.OnChangePinClicked) },
            ),
            devicesActionCardState = EpsCardState(
                onClick = { onUiEvent(MainContainerUiEvent.OnDevicesClicked) },
            ),
            notificationsActionCardState = EpsCardState(),
            orderCardState = EpsCardState(),
            editBackButtonState = EpsButtonState(
                text = "Назад",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnEditProfileBackClicked) },
            ),
            editNameTextFieldState = EpsTextFieldState(
                value = source.editProfileName,
                label = "Имя и фамилия",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnEditProfileNameChanged(it)) },
            ),
            editPhoneTextFieldState = EpsTextFieldState(
                value = source.editProfilePhone,
                label = "Телефон",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                onValueChange = { onUiEvent(MainContainerUiEvent.OnEditProfilePhoneChanged(it)) },
            ),
            editEmailTextFieldState = EpsTextFieldState(
                value = profile.email,
                label = "Email",
                enabled = false,
            ),
            editAddressTextFieldState = EpsTextFieldState(
                value = source.editProfileAddress,
                label = "Адрес доставки по умолчанию",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnEditProfileAddressChanged(it)) },
            ),
            editSaveButtonState = EpsButtonState(
                text = "Сохранить изменения",
                onClick = { onUiEvent(MainContainerUiEvent.OnSaveProfileClicked) },
            ),
        )
    }

    private fun ShopProduct.toUiState(cardOnClick: () -> Unit): ProductUiState =
        ProductUiState(
            id = id,
            name = name,
            category = category,
            description = description,
            price = priceRub,
            priceText = formatRub(priceRub),
            stock = stock,
            rating = rating,
            reviews = reviews,
            imageUrl = imageUrl,
            imageState = EpsImagePlaceholderState(label = imageLabel, color = imageColor),
            cardState = EpsCardState(onClick = cardOnClick),
        )

    private fun ShopOrder.toUiState(): OrderUiState =
        OrderUiState(
            number = number,
            status = status.title,
            total = formatRub(totalRub),
            deliveryAddress = deliveryAddress,
            paymentMethod = paymentMethod.title,
            color = status.color,
        )

    private val MainTab.title: String
        get() = when (this) {
            MainTab.Home -> "Главная"
            MainTab.Catalog -> "Каталог"
            MainTab.Cart -> "Корзина"
            MainTab.Profile -> "Профиль"
        }

    private val ShopProduct.imageLabel: String
        get() = name.split(" ")
            .filter { it.isNotBlank() }
            .take(2)
            .mapNotNull { it.firstOrNull()?.uppercaseChar()?.toString() }
            .joinToString("")
            .ifBlank { "SK" }

    private val ShopProduct.imageColor: Color
        get() = when (category) {
            "Электроника" -> Color(0xFFE4EDFF)
            "Дом" -> Color(0xFFE9F7EF)
            "Спорт" -> Color(0xFFFFF3D8)
            "Дети" -> Color(0xFFFFE7EF)
            else -> Color(0xFFF0ECFF)
        }

    private val ShopOrderStatus.title: String
        get() = when (this) {
            ShopOrderStatus.Created -> "Создан"
            ShopOrderStatus.Delivering -> "Доставляется"
            ShopOrderStatus.Completed -> "Выполнен"
            ShopOrderStatus.Cancelled -> "Отменен"
        }

    private val ShopOrderStatus.color: Color
        get() = when (this) {
            ShopOrderStatus.Created -> Color(0xFF2F6FED)
            ShopOrderStatus.Delivering -> Color(0xFF2F6FED)
            ShopOrderStatus.Completed -> Color(0xFF0F7A3B)
            ShopOrderStatus.Cancelled -> Color(0xFFC0392B)
        }

    private fun String.toPaymentMethod(): ShopPaymentMethod =
        when (this) {
            "СБП" -> ShopPaymentMethod.Sbp
            "При получении" -> ShopPaymentMethod.OnDelivery
            else -> ShopPaymentMethod.Card
        }

    private val ShopPaymentMethod.title: String
        get() = when (this) {
            ShopPaymentMethod.Card -> "Карта"
            ShopPaymentMethod.Sbp -> "СБП"
            ShopPaymentMethod.OnDelivery -> "При получении"
        }

    companion object {
        private const val ALL_CATEGORY = "Все"

        private val paymentMethods = listOf("Карта", "СБП", "При получении")

        private fun formatRub(value: Int): String {
            val raw = value.toString()
            return raw.reversed().chunked(3).joinToString(" ").reversed() + " RUB"
        }
    }
}
