package com.example.kursovikkmp.home.data

import com.example.kursovikkmp.home.domain.ShopCartItem
import com.example.kursovikkmp.home.domain.ShopOrder
import com.example.kursovikkmp.home.domain.ShopOrderStatus
import com.example.kursovikkmp.home.domain.ShopPaymentMethod
import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.network.shop.AddCartItemRequest
import com.example.kursovikkmp.network.shop.AddressDto
import com.example.kursovikkmp.network.shop.CartDto
import com.example.kursovikkmp.network.shop.CategoryDto
import com.example.kursovikkmp.network.shop.CreateOrderRequest
import com.example.kursovikkmp.network.shop.OrderDto
import com.example.kursovikkmp.network.shop.ProductDto
import com.example.kursovikkmp.network.shop.ProductSummaryDto
import com.example.kursovikkmp.network.shop.ShopApi
import com.example.kursovikkmp.network.shop.UpdateCartItemRequest
import com.example.kursovikkmp.network.shop.UpsertAddressRequest
import com.example.kursovikkmp.remoteresult.RemoteResult

class BackendShopRepository(
    private val shopApi: ShopApi,
    private val networkBaseUrl: String,
) : ShopRepository {
    private var categoriesById: Map<String, String> = emptyMap()
    private var categoryIdsByName: Map<String, String> = emptyMap()

    override suspend fun getCategories(): List<String> =
        loadCategories().map { it.name }

    override suspend fun getProducts(query: String, category: String?): List<ShopProduct> {
        val categoryId = category?.let { categoryIds()[it] }
        val response = if (query.isBlank()) {
            shopApi.getProducts(categoryId)
        } else {
            shopApi.searchProducts(query = query, categoryId = categoryId)
        }
        return when (response) {
            is RemoteResult.Success -> response.data.items.map { it.toDomain() }
            is RemoteResult.Error -> emptyList()
        }
    }

    override suspend fun getPopularProducts(limit: Int): List<ShopProduct> =
        when (val response = shopApi.getPopularProducts(limit)) {
            is RemoteResult.Success -> response.data.map { it.toDomain() }
            is RemoteResult.Error -> emptyList()
        }

    override suspend fun getProduct(id: String): ShopProduct? =
        when (val response = shopApi.getProduct(id)) {
            is RemoteResult.Success -> response.data.toDomain()
            is RemoteResult.Error -> null
        }

    override suspend fun getCartItems(): List<ShopCartItem> =
        when (val response = shopApi.getCart()) {
            is RemoteResult.Success ->
                response.data.items.mapNotNull { item ->
                    getProduct(item.productId)?.let { product ->
                        ShopCartItem(
                            product = product,
                            quantity = item.quantity,
                            serverTotalRub = null,
                        )
                    }
                }

            is RemoteResult.Error -> emptyList()
        }

    // Возвращает серверный totalAmount корзины (M8: клиент не считает сумму сам).
    suspend fun getCartTotal(): Double? =
        when (val response = shopApi.getCart()) {
            is RemoteResult.Success -> response.data.totalAmount.toRubDouble()
            is RemoteResult.Error -> null
        }

    override suspend fun getOrders(): List<ShopOrder> {
        val addressesById = loadAddresses().associate { it.id to it.toText() }
        return when (val response = shopApi.getOrders()) {
            is RemoteResult.Success -> response.data.items.map { it.toDomain(addressesById[it.deliveryAddressId]) }
            is RemoteResult.Error -> emptyList()
        }
    }

    override suspend fun addToCart(productId: String, quantity: Int): Boolean =
        when (shopApi.addToCart(AddCartItemRequest(productId = productId, quantity = quantity))) {
            is RemoteResult.Success -> true
            is RemoteResult.Error -> false
        }

    override suspend fun setCartQuantity(productId: String, quantity: Int): Boolean =
        when {
            quantity <= 0 ->
                when (shopApi.deleteCartItem(productId)) {
                    is RemoteResult.Success -> true
                    is RemoteResult.Error -> false
                }

            else ->
                when (shopApi.updateCartItem(productId, UpdateCartItemRequest(quantity = quantity))) {
                    is RemoteResult.Success -> true
                    is RemoteResult.Error -> false
                }
        }

    // M7: переиспользует существующий адрес, если он уже сохранён.
    override suspend fun checkout(address: String, paymentMethod: ShopPaymentMethod): ShopOrder? {
        if (address.isBlank()) return null

        val addressRequest = address.toAddressRequest()
        val addressId = findOrCreateAddress(addressRequest) ?: return null

        val order = when (
            val orderResponse = shopApi.createOrder(
                CreateOrderRequest(
                    deliveryAddressId = addressId,
                    paymentMethod = paymentMethod.toBackend(),
                ),
            )
        ) {
            is RemoteResult.Success -> orderResponse.data
            is RemoteResult.Error -> return null
        }

        order.paymentId?.let { paymentId ->
            if (shopApi.confirmPayment(paymentId) is RemoteResult.Error) {
                // Возвращаем созданный заказ, даже если подтверждение оплаты не прошло —
                // заказ существует со статусом CREATED, оплата PENDING, можно подтвердить позже.
                return order.toDomain(deliveryAddress = address.trim(), paymentMethodOverride = paymentMethod)
            }
        }

        return order.toDomain(deliveryAddress = address.trim(), paymentMethodOverride = paymentMethod)
    }

    // M7: ищет существующий адрес с теми же полями перед созданием нового.
    private suspend fun findOrCreateAddress(request: UpsertAddressRequest): String? {
        val existing = loadAddresses()
        val match = existing.firstOrNull { addr ->
            addr.city.trim().equals(request.city.trim(), ignoreCase = true) &&
                addr.street.trim().equals(request.street.trim(), ignoreCase = true) &&
                addr.house.trim().equals(request.house.trim(), ignoreCase = true) &&
                addr.apartment.trim().equals(request.apartment.trim(), ignoreCase = true)
        }
        if (match != null) return match.id
        return when (val addressResponse = shopApi.createAddress(request)) {
            is RemoteResult.Success -> addressResponse.data.id
            is RemoteResult.Error -> null
        }
    }

    private suspend fun ProductSummaryDto.toDomain(): ShopProduct =
        ShopProduct(
            id = id,
            name = name,
            category = categoryNames()[categoryId] ?: categoryId,
            description = description,
            priceRub = (discountPrice ?: price).toRubDouble(),
            stock = stock,
            rating = rating ?: 0.0,
            reviews = reviewsCount,
            imageUrl = imageUrls.firstOrNull()?.let { resolveImageUrl(it) },
        )

    private suspend fun ProductDto.toDomain(): ShopProduct =
        ShopProduct(
            id = id,
            name = name,
            category = categoryNames()[categoryId] ?: categoryId,
            description = description,
            priceRub = (discountPrice ?: price).toRubDouble(),
            stock = stock,
            rating = rating ?: 0.0,
            reviews = reviewsCount,
            imageUrl = imageUrls.firstOrNull()?.let { resolveImageUrl(it) },
        )

    private fun resolveImageUrl(url: String): String =
        if (url.startsWith("http")) url else "${networkBaseUrl.trimEnd('/')}$url"

    // M9: полное маппинг статусов заказа из README.
    private fun OrderDto.toDomain(
        deliveryAddress: String? = null,
        paymentMethodOverride: ShopPaymentMethod? = null,
    ): ShopOrder =
        ShopOrder(
            number = number,
            status = when (status) {
                "CREATED" -> ShopOrderStatus.Created
                "PAID" -> ShopOrderStatus.Paid
                "ASSEMBLING" -> ShopOrderStatus.Assembling
                "DELIVERING" -> ShopOrderStatus.Delivering
                "COMPLETED" -> ShopOrderStatus.Completed
                "CANCELLED" -> ShopOrderStatus.Cancelled
                else -> ShopOrderStatus.Created
            },
            totalRub = totalAmount.toRubDouble(),
            deliveryAddress = deliveryAddress ?: deliveryAddressId,
            paymentMethod = paymentMethodOverride ?: ShopPaymentMethod.Card,
        )

    private suspend fun loadCategories(): List<CategoryDto> =
        when (val response = shopApi.getCategories()) {
            is RemoteResult.Success -> {
                categoriesById = response.data.associate { it.id to it.name }
                categoryIdsByName = response.data.associate { it.name to it.id }
                response.data
            }

            is RemoteResult.Error -> emptyList()
        }

    private suspend fun categoryNames(): Map<String, String> {
        if (categoriesById.isEmpty()) loadCategories()
        return categoriesById
    }

    private suspend fun categoryIds(): Map<String, String> {
        if (categoryIdsByName.isEmpty()) loadCategories()
        return categoryIdsByName
    }

    private suspend fun loadAddresses(): List<AddressDto> =
        when (val response = shopApi.getAddresses()) {
            is RemoteResult.Success -> response.data
            is RemoteResult.Error -> emptyList()
        }

    // M7: улучшенный парсинг адреса — поддержка "город, улица, дом, квартира".
    private fun String.toAddressRequest(): UpsertAddressRequest {
        val normalized = trim()
        val parts = normalized.split(",").map { it.trim() }.filter { it.isNotBlank() }
        return when {
            parts.size >= 4 -> UpsertAddressRequest(
                city = parts[0],
                street = parts[1],
                house = parts[2],
                apartment = parts[3],
            )
            parts.size == 3 -> UpsertAddressRequest(
                city = parts[0],
                street = parts[1],
                house = parts[2],
            )
            parts.size == 2 -> UpsertAddressRequest(
                city = parts[0],
                street = parts[1],
                house = "1",
            )
            else -> UpsertAddressRequest(
                city = normalized,
                street = normalized,
                house = "1",
            )
        }
    }

    private fun AddressDto.toText(): String =
        listOf(city, street, house, apartment)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .joinToString(", ")
}

private fun ShopPaymentMethod.toBackend(): String =
    when (this) {
        ShopPaymentMethod.Card -> "CARD"
        ShopPaymentMethod.Sbp -> "SBP"
        ShopPaymentMethod.OnDelivery -> "ON_DELIVERY"
    }

// M8: сохраняем копейки как Double, не отбрасываем дробную часть.
internal fun String.toRubDouble(): Double =
    toDoubleOrNull() ?: substringBefore('.').toDoubleOrNull() ?: 0.0
