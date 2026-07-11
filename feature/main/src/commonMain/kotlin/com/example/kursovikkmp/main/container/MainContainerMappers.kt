package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.uikit.component.card.EpsCardState
import com.example.kursovikkmp.uikit.component.quantity.EpsQuantityStepperState
import com.example.kursovikkmp.uikit.component.shop.EpsCartContentState
import com.example.kursovikkmp.uikit.component.shop.EpsCartEmptyState
import com.example.kursovikkmp.uikit.component.shop.EpsCartItemState
import com.example.kursovikkmp.uikit.component.shop.EpsCartTotalState
import com.example.kursovikkmp.uikit.component.shop.EpsCatalogContentState
import com.example.kursovikkmp.uikit.component.shop.EpsDeviceListContentState
import com.example.kursovikkmp.uikit.component.shop.EpsDeviceRowState
import com.example.kursovikkmp.uikit.component.shop.EpsEditAvatarState
import com.example.kursovikkmp.uikit.component.shop.EpsEditProfileContentState
import com.example.kursovikkmp.uikit.component.shop.EpsHomeContentState
import com.example.kursovikkmp.uikit.component.shop.EpsOrderRowState
import com.example.kursovikkmp.uikit.component.shop.EpsOrderHistoryContentState
import com.example.kursovikkmp.uikit.component.shop.EpsPaymentSelectorState
import com.example.kursovikkmp.uikit.component.shop.EpsProfileActionState
import com.example.kursovikkmp.uikit.component.shop.EpsProductDetailsContentState
import com.example.kursovikkmp.uikit.component.shop.EpsProductDetailsState
import com.example.kursovikkmp.uikit.component.shop.EpsProductState
import com.example.kursovikkmp.uikit.component.shop.EpsProfileActionsState
import com.example.kursovikkmp.uikit.component.shop.EpsProfileContentState
import com.example.kursovikkmp.uikit.component.shop.EpsProfileFieldState
import com.example.kursovikkmp.uikit.component.shop.EpsProfileHeaderState
import com.example.kursovikkmp.uikit.component.shop.EpsScreenHeaderState
import com.example.kursovikkmp.uikit.component.shop.EpsSectionHeaderState
import com.example.kursovikkmp.uikit.component.shop.EpsShopHeaderState

internal fun String.initials(): String {
    val parts = trim().split(" ").filter { it.isNotBlank() }
    return parts.take(2).mapNotNull { it.firstOrNull()?.uppercaseChar()?.toString() }.joinToString("").ifBlank { "SK" }
}

internal fun ProductUiState.toProductState(): EpsProductState =
    EpsProductState(
        name = name,
        description = description,
        priceText = priceText,
        ratingText = "$rating *",
        imageUrl = imageUrl,
        imageState = imageState,
        cardState = cardState,
    )

internal fun ProductUiState.toDetailsState(quantityStepperState: EpsQuantityStepperState): EpsProductDetailsState =
    EpsProductDetailsState(
        name = name,
        ratingText = "$rating *   $reviews отзывов",
        priceText = priceText,
        description = description,
        stockText = "Остаток: $stock шт.",
        imageUrl = imageUrl,
        imageState = imageState,
        quantityStepperState = quantityStepperState,
    )

internal fun CartItemUiState.toCartItemState(): EpsCartItemState =
    EpsCartItemState(
        productName = product.name,
        priceText = product.priceText,
        imageState = product.imageState,
        cardState = cardState,
        quantityStepperState = quantityStepperState,
    )

internal fun OrderUiState.toOrderRowState(cardState: EpsCardState): EpsOrderRowState =
    EpsOrderRowState(
        number = number,
        status = status,
        total = total,
        deliveryAddress = deliveryAddress,
        paymentMethod = paymentMethod,
        statusColor = color,
        cardState = cardState,
    )

internal fun DeviceUiState.toDeviceRowState(): EpsDeviceRowState =
    EpsDeviceRowState(
        name = name,
        subtitle = "Последний вход: $lastUsedText",
        currentLabel = if (isCurrent) "Текущее" else null,
        cardState = cardState,
        revokeButtonState = revokeButtonState,
    )

internal fun MainContainerState.toHomeContentState(): EpsHomeContentState =
    EpsHomeContentState(
        headerState = EpsShopHeaderState(
            title = "ShopKMP",
            subtitle = "Покупки в несколько касаний",
            actionButtonState = homeProfileButtonState,
        ),
        searchState = homeSearchState,
        categoriesHeaderState = EpsSectionHeaderState(title = "Категории"),
        categoryStates = homeCategoryStates,
        popularHeaderState = EpsSectionHeaderState(
            title = "Популярное",
            subtitle = "В корзине: ${cart.values.sum()}",
            actionButtonState = homeCatalogButtonState,
        ),
        popularProducts = popularProducts.map { it.toProductState() },
    )

internal fun MainContainerState.toCatalogContentState(): EpsCatalogContentState =
    EpsCatalogContentState(
        headerState = EpsScreenHeaderState(title = "Каталог"),
        searchState = catalogSearchState,
        categoryStates = catalogCategoryStates,
        products = catalogProducts.map { it.toProductState() },
    )

internal fun MainContainerState.toCartContentState(): EpsCartContentState =
    EpsCartContentState(
        headerState = EpsScreenHeaderState(title = "Корзина"),
        items = cartItems.map { it.toCartItemState() },
        emptyState = EpsCartEmptyState(
            title = "Корзина пуста",
            subtitle = "Добавьте товары из каталога, чтобы оформить заказ.",
            cardState = emptyCartCardState,
        ),
        dividerState = cartDividerState,
        totalState = EpsCartTotalState(cartTotalText),
        cityTextFieldState = cartCityTextFieldState,
        streetTextFieldState = cartStreetTextFieldState,
        houseTextFieldState = cartHouseTextFieldState,
        apartmentTextFieldState = cartApartmentTextFieldState,
        paymentSelectorState = EpsPaymentSelectorState(
            title = "Оплата",
            buttonStates = paymentButtonStates,
        ),
        checkoutButtonState = checkoutButtonState,
        checkoutStatusMessage = checkoutStatusMessage,
    )

internal fun MainContainerState.toProductDetailsContentState(): EpsProductDetailsContentState? {
    val product = selectedProduct ?: return null
    return EpsProductDetailsContentState(
        headerState = EpsScreenHeaderState(
            title = "Товар",
            backButtonState = detailsBackButtonState,
        ),
        detailsState = product.toDetailsState(detailsQuantityStepperState),
        addToCartButtonState = addToCartButtonState,
    )
}

internal fun MainContainerState.toProfileContentState(): EpsProfileContentState =
    EpsProfileContentState(
        headerState = EpsScreenHeaderState(
            title = "Профиль",
            actionButtonState = profileEditButtonState,
        ),
        profileHeaderState = EpsProfileHeaderState(
            initials = profileName.initials(),
            name = profileName,
            email = profileEmail,
        ),
        phoneFieldState = EpsProfileFieldState("Телефон", profilePhone),
        addressFieldState = EpsProfileFieldState("Адрес доставки", profileAddress),
        orderHistoryButtonState = orderHistoryButtonState,
        actionsState = EpsProfileActionsState(
            actions = listOf(
                EpsProfileActionState("Сменить PIN-код", changePinActionCardState),
                EpsProfileActionState("Мои устройства", devicesActionCardState),
                EpsProfileActionState("Уведомления", notificationsActionCardState),
            ),
        ),
        logoutButtonState = profileLogoutButtonState,
    )

internal fun MainContainerState.toOrderHistoryContentState(): EpsOrderHistoryContentState =
    EpsOrderHistoryContentState(
        headerState = EpsScreenHeaderState(
            title = "Мои заказы",
            backButtonState = orderHistoryBackButtonState,
        ),
        orders = orders.map { it.toOrderRowState(orderCardState) },
    )

internal fun MainContainerState.toDeviceListContentState(): EpsDeviceListContentState =
    EpsDeviceListContentState(
        headerState = EpsScreenHeaderState(
            title = "Мои устройства",
            backButtonState = devicesBackButtonState,
        ),
        devices = devices.map { it.toDeviceRowState() },
        emptyState = EpsCartEmptyState(
            title = "PIN не настроен",
            subtitle = "Создайте PIN-код, чтобы входить быстрее на этом устройстве.",
            cardState = emptyDevicesCardState,
        ),
    )

internal fun MainContainerState.toEditProfileContentState(): EpsEditProfileContentState =
    EpsEditProfileContentState(
        headerState = EpsScreenHeaderState(
            title = "Редактирование профиля",
            backButtonState = editBackButtonState,
        ),
        avatarState = EpsEditAvatarState(
            initials = editProfileName.initials(),
            actionText = "Изменить фото",
        ),
        nameTextFieldState = editNameTextFieldState,
        phoneTextFieldState = editPhoneTextFieldState,
        emailTextFieldState = editEmailTextFieldState,
        addressTextFieldState = editAddressTextFieldState,
        saveButtonState = editSaveButtonState,
    )
