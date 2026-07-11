package com.example.kursovikkmp.main.container

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import com.example.kursovikkmp.auth.domain.AuthPinDevice
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.home.domain.CheckoutUseCase
import com.example.kursovikkmp.home.domain.ShopCheckoutResult
import com.example.kursovikkmp.home.domain.ShopOrder
import com.example.kursovikkmp.home.domain.ShopOrderStatus
import com.example.kursovikkmp.home.domain.ShopPaymentMethod
import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.mvvm.BaseViewModel
import com.example.kursovikkmp.profile.domain.CustomerProfile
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
import androidx.lifecycle.viewModelScope
import com.example.kursovikkmp.uikit.component.topbar.EpsTopBarState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop

@OptIn(kotlinx.coroutines.FlowPreview::class)
class MainContainerViewModel(
    private val authService: AuthService,
    private val shopRepository: ShopRepository,
    private val checkoutUseCase: CheckoutUseCase,
    private val profileRepository: ProfileRepository,
    private val cartViewModel: CartViewModel,
    private val catalogViewModel: CatalogViewModel,
    private val homeViewModel: HomeViewModel,
) :
    BaseViewModel<MainContainerUiEvent, MainContainerState>(MainContainerState()) {

    private var cachedCategories: List<String> = emptyList()
    private var cachedProfile: CustomerProfile? = null
    private var cachedDevices: List<AuthPinDevice> = emptyList()
    private var cachedOrders: List<ShopOrder> = emptyList()
    private var cachedOrdersTotalPages: Int = 0

    private val searchQueryFlow = MutableStateFlow("")

    init {
        updateStateSuspend {
            refreshStableData()
            loadHomeData(this)
        }

        viewModelScope.launch {
            searchQueryFlow
                .debounce(400)
                .distinctUntilChanged()
                .drop(1)
                .collectLatest { query ->
                    val newState = loadCatalogData(state.copy(catalogQuery = query, catalogPage = 0))
                    updateState { newState }
                }
        }
    }

    private suspend fun refreshStableData() {
        cachedCategories = shopRepository.getCategories() ?: emptyList()
        cachedProfile = profileRepository.getProfile()
        cachedDevices = authService.getPinDevices()
        val ordersResult = shopRepository.getOrders(page = 0)
        if (ordersResult != null) {
            cachedOrders = ordersResult.first
            cachedOrdersTotalPages = ordersResult.second
        } else {
            cachedOrders = emptyList()
            cachedOrdersTotalPages = 0
        }
    }

    private suspend fun refreshProfile() {
        cachedProfile = profileRepository.getProfile()
    }

    private suspend fun refreshDevices() {
        cachedDevices = authService.getPinDevices()
    }

    private suspend fun refreshOrders() {
        val ordersResult = shopRepository.getOrders(page = 0)
        if (ordersResult != null) {
            cachedOrders = ordersResult.first
            cachedOrdersTotalPages = ordersResult.second
        } else {
            cachedOrders = emptyList()
            cachedOrdersTotalPages = 0
        }
    }

    override fun initTopBarState(): suspend EpsTopBarState.() -> EpsTopBarState = {
        copy(showBackButton = false)
    }

    override fun processUiEvent(event: MainContainerUiEvent) {
        when (event) {
            is MainContainerUiEvent.OnTabSelected -> updateStateSuspend {
                val base = copy(
                    selectedTab = event.tab,
                    selectedProductId = null,
                    isEditingProfile = false,
                    isOrderHistoryOpen = false,
                    isDevicesOpen = false,
                )
                when (event.tab) {
                    MainTab.Home -> loadHomeData(base)
                    MainTab.Catalog -> loadCatalogData(base.copy(catalogPage = 0))
                    MainTab.Cart -> loadCartData(base)
                    MainTab.Profile -> loadProfileData(base)
                }
            }
            is MainContainerUiEvent.OnProductSelected -> updateStateSuspend {
                val existingProduct = catalogProducts.firstOrNull { it.id == event.productId }
                    ?: popularProducts.firstOrNull { it.id == event.productId }
                    ?: cartItems.firstOrNull { it.product.id == event.productId }?.product
                copy(
                    selectedProductId = event.productId,
                    detailsQuantity = 1,
                    selectedProduct = existingProduct,
                    detailsQuantityStepperState = EpsQuantityStepperState(
                        value = 1,
                        decreaseEnabled = false,
                        increaseEnabled = existingProduct?.let { 1 < it.stock } ?: false,
                        onDecrease = { onUiEvent(MainContainerUiEvent.OnDetailsQuantityDecreaseClicked) },
                        onIncrease = { onUiEvent(MainContainerUiEvent.OnDetailsQuantityIncreaseClicked) },
                    ),
                    addToCartButtonState = EpsButtonState(
                        text = "Добавить в корзину",
                        enabled = existingProduct != null,
                        onClick = { onUiEvent(MainContainerUiEvent.OnAddToCartClicked) },
                    ),
                    detailsBackButtonState = EpsButtonState(
                        text = "Назад",
                        type = EpsButtonType.Secondary,
                        onClick = { onUiEvent(MainContainerUiEvent.OnDetailsBackClicked) },
                    ),
                )
            }
            MainContainerUiEvent.OnDetailsBackClicked -> updateStateSuspend {
                copy(selectedProductId = null, selectedProduct = null)
            }
            MainContainerUiEvent.OnDetailsQuantityDecreaseClicked -> updateStateSuspend {
                val newQuantity = (detailsQuantity - 1).coerceAtLeast(1)
                copy(
                    detailsQuantity = newQuantity,
                    detailsQuantityStepperState = detailsQuantityStepperState.copy(
                        value = newQuantity,
                        decreaseEnabled = newQuantity > 1,
                        increaseEnabled = selectedProduct?.let { newQuantity < it.stock } ?: false,
                    ),
                )
            }
            MainContainerUiEvent.OnDetailsQuantityIncreaseClicked -> updateStateSuspend {
                val maxStock = selectedProduct?.stock ?: detailsQuantity
                val newQuantity = (detailsQuantity + 1).coerceAtMost(maxStock)
                copy(
                    detailsQuantity = newQuantity,
                    detailsQuantityStepperState = detailsQuantityStepperState.copy(
                        value = newQuantity,
                        decreaseEnabled = newQuantity > 1,
                        increaseEnabled = selectedProduct?.let { newQuantity < it.stock } ?: false,
                    ),
                )
            }
            MainContainerUiEvent.OnAddToCartClicked -> updateStateSuspend {
                val productId = selectedProductId ?: return@updateStateSuspend this
                val added = shopRepository.addToCart(productId = productId, quantity = detailsQuantity)
                if (added) {
                    loadCartData(
                        copy(
                            selectedProductId = null,
                            selectedProduct = null,
                            selectedTab = MainTab.Cart,
                            detailsQuantity = 1,
                            checkoutStatusMessage = null,
                        ),
                    )
                } else {
                    copy(checkoutStatusMessage = "Не удалось добавить товар в корзину")
                }
            }
            is MainContainerUiEvent.OnHomeSearchChanged -> {
                searchQueryFlow.value = event.value
                updateStateSuspend {
                    copy(catalogQuery = event.value, selectedTab = MainTab.Catalog, checkoutStatusMessage = null)
                }
            }
            is MainContainerUiEvent.OnCatalogQueryChanged -> {
                searchQueryFlow.value = event.value
                updateStateSuspend {
                    copy(catalogQuery = event.value, checkoutStatusMessage = null)
                }
            }
            is MainContainerUiEvent.OnCategorySelected -> updateStateSuspend {
                loadCatalogData(copy(selectedCategory = event.value, selectedTab = MainTab.Catalog, catalogPage = 0))
            }
            is MainContainerUiEvent.OnCartQuantityChanged -> updateStateSuspend {
                val updated = shopRepository.setCartQuantity(productId = event.productId, quantity = event.quantity)
                loadCartData(copy(checkoutStatusMessage = if (updated) null else "Не удалось обновить корзину"))
            }
            is MainContainerUiEvent.OnCheckoutCityChanged -> updateStateSuspend {
                copy(
                    checkoutCity = event.value,
                    checkoutStatusMessage = null,
                    cartCityTextFieldState = cartCityTextFieldState.copy(value = event.value),
                )
            }
            is MainContainerUiEvent.OnCheckoutStreetChanged -> updateStateSuspend {
                copy(
                    checkoutStreet = event.value,
                    checkoutStatusMessage = null,
                    cartStreetTextFieldState = cartStreetTextFieldState.copy(value = event.value),
                )
            }
            is MainContainerUiEvent.OnCheckoutHouseChanged -> updateStateSuspend {
                copy(
                    checkoutHouse = event.value,
                    checkoutStatusMessage = null,
                    cartHouseTextFieldState = cartHouseTextFieldState.copy(value = event.value),
                )
            }
            is MainContainerUiEvent.OnCheckoutApartmentChanged -> updateStateSuspend {
                copy(
                    checkoutApartment = event.value,
                    checkoutStatusMessage = null,
                    cartApartmentTextFieldState = cartApartmentTextFieldState.copy(value = event.value),
                )
            }
            is MainContainerUiEvent.OnPaymentMethodSelected -> updateStateSuspend {
                copy(
                    paymentMethod = event.value,
                    checkoutStatusMessage = null,
                    paymentButtonStates = paymentMethods.map { method ->
                        EpsButtonState(
                            text = method,
                            type = if (event.value == method) EpsButtonType.Primary else EpsButtonType.Secondary,
                            onClick = { onUiEvent(MainContainerUiEvent.OnPaymentMethodSelected(method)) },
                        )
                    },
                )
            }
            MainContainerUiEvent.OnCheckoutClicked -> updateStateSuspend {
                if (checkoutCity.isBlank() || checkoutStreet.isBlank() || checkoutHouse.isBlank()) {
                    copy(checkoutStatusMessage = "Заполните город, улицу и дом")
                } else {
                    when (val result = checkoutUseCase.execute(
                        city = checkoutCity,
                        street = checkoutStreet,
                        house = checkoutHouse,
                        apartment = checkoutApartment,
                        paymentMethod = paymentMethod.toPaymentMethod(),
                    )) {
                        is ShopCheckoutResult.Success -> {
                            refreshOrders()
                            loadCartData(
                                copy(
                                    checkoutStatusMessage = "Заказ #${result.order.number} создан. Оплата ожидает подтверждения.",
                                ),
                            )
                        }
                        is ShopCheckoutResult.Error -> {
                            val message = when (result.errorCode) {
                                "OUT_OF_STOCK" -> {
                                    val items = result.details?.get("items")
                                    if (items != null) "Товары закончились: $items"
                                    else "Некоторые товары закончились"
                                }
                                "ADDRESS_NOT_FOUND" -> "Адрес доставки не найден"
                                "CART_IS_EMPTY" -> "Корзина пуста"
                                else -> "Не удалось оформить заказ"
                            }
                            loadCartData(copy(checkoutStatusMessage = message))
                        }
                    }
                }
            }
            MainContainerUiEvent.OnEditProfileClicked -> updateStateSuspend {
                val profile = cachedProfile ?: return@updateStateSuspend this
                copy(
                    isEditingProfile = true,
                    editProfileName = profile.fullName,
                    editProfilePhone = profile.phone,
                    editProfileAddress = profile.defaultAddress,
                    editNameTextFieldState = EpsTextFieldState(
                        value = profile.fullName,
                        label = "Имя и фамилия",
                        onValueChange = { onUiEvent(MainContainerUiEvent.OnEditProfileNameChanged(it)) },
                    ),
                    editPhoneTextFieldState = EpsTextFieldState(
                        value = profile.phone,
                        label = "Телефон",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        onValueChange = { onUiEvent(MainContainerUiEvent.OnEditProfilePhoneChanged(it)) },
                    ),
                    editAddressTextFieldState = EpsTextFieldState(
                        value = profile.defaultAddress,
                        label = "Адрес доставки по умолчанию",
                        onValueChange = { onUiEvent(MainContainerUiEvent.OnEditProfileAddressChanged(it)) },
                    ),
                )
            }
            MainContainerUiEvent.OnEditProfileBackClicked -> updateStateSuspend {
                copy(isEditingProfile = false)
            }
            MainContainerUiEvent.OnOrderHistoryClicked -> updateStateSuspend {
                loadOrderHistoryData(copy(isOrderHistoryOpen = true))
            }
            MainContainerUiEvent.OnOrderHistoryBackClicked -> updateStateSuspend {
                copy(isOrderHistoryOpen = false)
            }
            MainContainerUiEvent.OnDevicesClicked -> updateStateSuspend {
                copy(isDevicesOpen = true)
            }
            MainContainerUiEvent.OnDevicesBackClicked -> updateStateSuspend {
                copy(isDevicesOpen = false)
            }
            MainContainerUiEvent.OnChangePinClicked -> {
                navigate(com.example.kursovikkmp.navigation.NavigationAction.NavigateToChangePin)
            }
            is MainContainerUiEvent.OnDeviceRevokeClicked -> updateStateSuspend {
                authService.revokePinDevice(event.deviceId)
                refreshDevices()
                loadProfileData(this)
            }
            is MainContainerUiEvent.OnEditProfileNameChanged -> updateStateSuspend {
                copy(
                    editProfileName = event.value,
                    editNameTextFieldState = editNameTextFieldState.copy(value = event.value),
                )
            }
            is MainContainerUiEvent.OnEditProfilePhoneChanged -> updateStateSuspend {
                copy(
                    editProfilePhone = event.value,
                    editPhoneTextFieldState = editPhoneTextFieldState.copy(value = event.value),
                )
            }
            is MainContainerUiEvent.OnEditProfileAddressChanged -> updateStateSuspend {
                copy(
                    editProfileAddress = event.value,
                    editAddressTextFieldState = editAddressTextFieldState.copy(value = event.value),
                )
            }
            MainContainerUiEvent.OnSaveProfileClicked -> updateStateSuspend {
                profileRepository.updateProfile(
                    fullName = editProfileName,
                    phone = editProfilePhone,
                    defaultAddress = editProfileAddress,
                )
                refreshProfile()
                loadProfileData(copy(isEditingProfile = false))
            }
            MainContainerUiEvent.OnLogoutClicked -> updateStateSuspend {
                authService.logout()
                replaceRoot(com.example.kursovikkmp.navigation.NavigationAction.NavigateToLogin)
                MainContainerState()
            }
            MainContainerUiEvent.OnHomeRetryClicked -> updateStateSuspend {
                loadHomeData(this)
            }
            MainContainerUiEvent.OnCatalogLoadMore -> updateStateSuspend {
                if (catalogIsLoadingMore || catalogTotalPages <= 1 || catalogPage >= catalogTotalPages - 1) return@updateStateSuspend this
                val nextPage = catalogPage + 1
                val base = copy(catalogIsLoadingMore = true)
                val result = shopRepository.getProducts(
                    query = catalogQuery,
                    category = selectedCategory.takeIf { it != ALL_CATEGORY },
                    page = nextPage,
                )
                if (result == null) {
                    base.copy(catalogIsLoadingMore = false, catalogError = "Ошибка загрузки")
                } else {
                    val (products, totalPages) = result
                    val newProducts = products.map { product ->
                        product.toUiState(
                            cardOnClick = { onUiEvent(MainContainerUiEvent.OnProductSelected(product.id)) },
                        )
                    }
                    base.copy(
                        catalogProducts = catalogProducts + newProducts,
                        catalogPage = nextPage,
                        catalogTotalPages = totalPages,
                        catalogIsLoadingMore = false,
                    )
                }
            }
            MainContainerUiEvent.OnOrdersLoadMore -> updateStateSuspend {
                if (ordersIsLoadingMore || ordersTotalPages <= 1 || ordersPage >= ordersTotalPages - 1) return@updateStateSuspend this
                val nextPage = ordersPage + 1
                val base = copy(ordersIsLoadingMore = true)
                val result = shopRepository.getOrders(page = nextPage)
                if (result == null) {
                    base.copy(ordersIsLoadingMore = false)
                } else {
                    val (newItems, totalPages) = result
                    base.copy(
                        orders = orders + newItems.map { it.toUiState() },
                        ordersPage = nextPage,
                        ordersTotalPages = totalPages,
                        ordersIsLoadingMore = false,
                    )
                }
            }
            MainContainerUiEvent.OnCatalogRetryClicked -> updateStateSuspend {
                loadCatalogData(copy(catalogPage = 0))
            }
            MainContainerUiEvent.OnCartRetryClicked -> updateStateSuspend {
                loadCartData(this)
            }
        }
    }

    private fun loadCommonUi(source: MainContainerState): MainContainerState {
        val categories = cachedCategories
        return source.copy(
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
            detailsBackButtonState = EpsButtonState(
                text = "Назад",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnDetailsBackClicked) },
            ),
            cartCityTextFieldState = EpsTextFieldState(
                value = source.checkoutCity,
                label = "Город",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnCheckoutCityChanged(it)) },
            ),
            cartStreetTextFieldState = EpsTextFieldState(
                value = source.checkoutStreet,
                label = "Улица",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnCheckoutStreetChanged(it)) },
            ),
            cartHouseTextFieldState = EpsTextFieldState(
                value = source.checkoutHouse,
                label = "Дом",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnCheckoutHouseChanged(it)) },
            ),
            cartApartmentTextFieldState = EpsTextFieldState(
                value = source.checkoutApartment,
                label = "Квартира",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnCheckoutApartmentChanged(it)) },
            ),
            paymentButtonStates = paymentMethods.map { method ->
                EpsButtonState(
                    text = method,
                    type = if (source.paymentMethod == method) EpsButtonType.Primary else EpsButtonType.Secondary,
                    onClick = { onUiEvent(MainContainerUiEvent.OnPaymentMethodSelected(method)) },
                )
            },
            emptyCartCardState = EpsCardState(),
            cartDividerState = EpsDividerState(),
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
            devicesBackButtonState = EpsButtonState(
                text = "Назад",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnDevicesBackClicked) },
            ),
            editBackButtonState = EpsButtonState(
                text = "Назад",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnEditProfileBackClicked) },
            ),
            editSaveButtonState = EpsButtonState(
                text = "Сохранить изменения",
                onClick = { onUiEvent(MainContainerUiEvent.OnSaveProfileClicked) },
            ),
            editEmailTextFieldState = EpsTextFieldState(
                value = cachedProfile?.email.orEmpty(),
                label = "Email",
                enabled = false,
            ),
        )
    }

    private suspend fun loadHomeData(source: MainContainerState): MainContainerState {
        val products = homeViewModel.loadHomeData()
        if (products == null) {
            return loadCommonUi(source).copy(homeError = "Ошибка загрузки")
        }
        val popularProducts = products.map { product ->
            product.toUiState(
                cardOnClick = { onUiEvent(MainContainerUiEvent.OnProductSelected(product.id)) },
            )
        }
        return loadCommonUi(source).copy(
            popularProducts = popularProducts,
            homeError = null,
        )
    }

    private suspend fun loadCatalogData(source: MainContainerState): MainContainerState {
        val selectedCategory = source.selectedCategory.takeIf { it != ALL_CATEGORY }
        val result = catalogViewModel.loadCatalogData(
            query = source.catalogQuery,
            category = selectedCategory,
            page = source.catalogPage,
        )
        if (result == null) {
            return loadCommonUi(source).copy(catalogError = "Ошибка загрузки")
        }
        val (products, totalPages) = result
        val catalogProducts = products.map { product ->
            product.toUiState(
                cardOnClick = { onUiEvent(MainContainerUiEvent.OnProductSelected(product.id)) },
            )
        }
        val selectedProduct = catalogProducts.firstOrNull { it.id == source.selectedProductId }
        val quantity = source.detailsQuantity
        return loadCommonUi(source).copy(
            catalogProducts = catalogProducts,
            catalogPage = source.catalogPage,
            catalogTotalPages = totalPages,
            selectedProduct = selectedProduct,
            catalogError = null,
            detailsQuantityStepperState = EpsQuantityStepperState(
                value = quantity,
                decreaseEnabled = quantity > 1,
                increaseEnabled = selectedProduct?.let { quantity < it.stock } ?: false,
                onDecrease = { onUiEvent(MainContainerUiEvent.OnDetailsQuantityDecreaseClicked) },
                onIncrease = { onUiEvent(MainContainerUiEvent.OnDetailsQuantityIncreaseClicked) },
            ),
            addToCartButtonState = EpsButtonState(
                text = "Добавить в корзину",
                enabled = selectedProduct != null,
                onClick = { onUiEvent(MainContainerUiEvent.OnAddToCartClicked) },
            ),
        )
    }

    private suspend fun loadCartData(source: MainContainerState): MainContainerState {
        val result = cartViewModel.loadCartData()
        if (result == null) {
            return loadCommonUi(source).copy(cartError = "Ошибка загрузки")
        }
        val (items, serverTotalStr) = result
        val cartItems = items.map { item ->
            val cartProduct = item.product.toUiState(
                cardOnClick = { onUiEvent(MainContainerUiEvent.OnProductSelected(item.product.id)) },
            )
            CartItemUiState(
                product = cartProduct,
                quantity = item.quantity,
                cardState = EpsCardState(),
                quantityStepperState = EpsQuantityStepperState(
                    value = item.quantity,
                    onDecrease = {
                        onUiEvent(
                            MainContainerUiEvent.OnCartQuantityChanged(
                                item.product.id,
                                item.quantity - 1,
                            ),
                        )
                    },
                    onIncrease = {
                        onUiEvent(
                            MainContainerUiEvent.OnCartQuantityChanged(
                                item.product.id,
                                item.quantity + 1,
                            ),
                        )
                    },
                ),
            )
        }
        val cartTotalText = formatRub(serverTotalStr ?: "0")
        val cartQuantities = cartItems.associate { item -> item.product.id to item.quantity }
        return loadCommonUi(source).copy(
            cart = cartQuantities,
            cartItems = cartItems,
            cartTotalText = cartTotalText,
            cartError = null,
            checkoutButtonState = EpsButtonState(
                text = "Подтвердить заказ",
                enabled = cartItems.isNotEmpty(),
                onClick = { onUiEvent(MainContainerUiEvent.OnCheckoutClicked) },
            ),
            checkoutStatusMessage = source.checkoutStatusMessage,
        )
    }

    private suspend fun loadProfileData(source: MainContainerState): MainContainerState {
        val profile = cachedProfile ?: return loadCommonUi(source)
        val devices = cachedDevices.map { device ->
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
        return loadCommonUi(source).copy(
            profileName = profile.fullName,
            profileEmail = profile.email,
            profilePhone = profile.phone,
            profileAddress = profile.defaultAddress,
            devices = devices,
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
            editAddressTextFieldState = EpsTextFieldState(
                value = source.editProfileAddress,
                label = "Адрес доставки по умолчанию",
                onValueChange = { onUiEvent(MainContainerUiEvent.OnEditProfileAddressChanged(it)) },
            ),
        )
    }

    private fun loadOrderHistoryData(source: MainContainerState): MainContainerState {
        val orders = cachedOrders.map { it.toUiState() }
        return loadCommonUi(source).copy(
            orders = orders,
            ordersPage = 0,
            ordersTotalPages = cachedOrdersTotalPages,
            orderHistoryBackButtonState = EpsButtonState(
                text = "Назад",
                type = EpsButtonType.Secondary,
                onClick = { onUiEvent(MainContainerUiEvent.OnOrderHistoryBackClicked) },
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

    private val ShopOrderStatus.title: String
        get() = when (this) {
            ShopOrderStatus.Created -> "Создан"
            ShopOrderStatus.Paid -> "Оплачен"
            ShopOrderStatus.Assembling -> "Собирается"
            ShopOrderStatus.Delivering -> "Доставляется"
            ShopOrderStatus.Completed -> "Выполнен"
            ShopOrderStatus.Cancelled -> "Отменен"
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

        private fun formatRub(value: String): String {
            val parts = value.split(".")
            val rub = parts[0].toLongOrNull() ?: 0L
            val kop = parts.getOrElse(1) { "0" }.padEnd(2, '0').take(2)
            val grouped = rub.toString().reversed().chunked(3).joinToString(" ").reversed()
            return if (kop == "00") "$grouped RUB" else "$grouped.$kop RUB"
        }
    }
}
