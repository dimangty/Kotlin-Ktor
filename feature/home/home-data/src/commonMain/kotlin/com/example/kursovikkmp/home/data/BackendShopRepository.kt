package com.example.kursovikkmp.home.data

import com.example.kursovikkmp.home.domain.ShopCartItem
import com.example.kursovikkmp.home.domain.ShopCheckoutResult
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

    override suspend fun getCategories(): List<String>? =
        loadCategories()?.map { it.name }

    override suspend fun getProducts(query: String, category: String?, page: Int, size: Int, sort: String?): Pair<List<ShopProduct>, Int>? {
        val categoryId = category?.let { categoryIds()[it] }
        val response = if (query.isBlank()) {
            shopApi.getProducts(categoryId = categoryId, page = page, size = size, sort = sort)
        } else {
            shopApi.searchProducts(query = query, categoryId = categoryId, page = page, size = size)
        }
        return when (response) {
            is RemoteResult.Success -> Pair(response.data.items.map { it.toDomain() }, response.data.totalPages)
            is RemoteResult.Error -> null
        }
    }

    override suspend fun getPopularProducts(limit: Int): List<ShopProduct>? =
        when (val response = shopApi.getPopularProducts(limit)) {
            is RemoteResult.Success -> response.data.map { it.toDomain() }
            is RemoteResult.Error -> null
        }

    override suspend fun getProduct(id: String): ShopProduct? =
        when (val response = shopApi.getProduct(id)) {
            is RemoteResult.Success -> response.data.toDomain()
            is RemoteResult.Error -> null
        }

    override suspend fun getCartItems(): Pair<List<ShopCartItem>, String?>? =
        when (val response = shopApi.getCart()) {
            is RemoteResult.Success -> {
                val items = response.data.items.map { item ->
                    val product = ShopProduct(
                        id = item.productId,
                        name = item.productName,
                        category = "",
                        description = "",
                        priceRub = item.priceSnapshot,
                        stock = Int.MAX_VALUE,
                        rating = 0.0,
                        reviews = 0,
                        imageUrl = item.imageUrl?.let { resolveImageUrl(it) },
                    )
                    ShopCartItem(
                        product = product,
                        quantity = item.quantity,
                        serverTotalRub = null,
                    )
                }
                Pair(items, response.data.totalAmount)
            }

            is RemoteResult.Error -> null
        }

    // Возвращает серверный totalAmount корзины (M8: клиент не считает сумму сам).
    suspend fun getCartTotal(): String? =
        when (val response = shopApi.getCart()) {
            is RemoteResult.Success -> response.data.totalAmount
            is RemoteResult.Error -> null
        }

    override suspend fun getOrders(page: Int, size: Int): Pair<List<ShopOrder>, Int>? {
        val addressesById = loadAddresses()?.associate { it.id to it.toText() } ?: emptyMap()
        return when (val response = shopApi.getOrders(page = page, size = size)) {
            is RemoteResult.Success -> response.data.items.map { it.toDomain(addressesById[it.deliveryAddressId]) } to response.data.totalPages
            is RemoteResult.Error -> null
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

    override suspend fun checkout(
        city: String,
        street: String,
        house: String,
        apartment: String,
        paymentMethod: ShopPaymentMethod,
    ): ShopCheckoutResult {
        if (city.isBlank() && street.isBlank() && house.isBlank() && apartment.isBlank()) {
            return ShopCheckoutResult.Error(null, null)
        }

        val addressRequest = UpsertAddressRequest(
            city = city.trim(),
            street = street.trim(),
            house = house.trim(),
            apartment = apartment.trim(),
        )
        val addressId = findOrCreateAddress(addressRequest)
            ?: return ShopCheckoutResult.Error(null, null)

        val orderResponse = shopApi.createOrder(
            CreateOrderRequest(
                deliveryAddressId = addressId,
                paymentMethod = paymentMethod.toBackend(),
            ),
        )
        val order = when (orderResponse) {
            is RemoteResult.Success -> orderResponse.data
            is RemoteResult.Error.ServerError -> return ShopCheckoutResult.Error(
                orderResponse.errorCode,
                orderResponse.details,
            )
            is RemoteResult.Error -> return ShopCheckoutResult.Error(null, null)
        }

        val deliveryAddress = listOf(city, street, house, apartment)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .joinToString(", ")

        order.paymentId?.let { paymentId ->
            if (shopApi.confirmPayment(paymentId) is RemoteResult.Error) {
                return ShopCheckoutResult.Success(
                    order.toDomain(deliveryAddress = deliveryAddress, paymentMethodOverride = paymentMethod),
                )
            }
        }

        return ShopCheckoutResult.Success(
            order.toDomain(deliveryAddress = deliveryAddress, paymentMethodOverride = paymentMethod),
        )
    }

    // M7: ищет существующий адрес с теми же полями перед созданием нового.
    private suspend fun findOrCreateAddress(request: UpsertAddressRequest): String? {
        val existing = loadAddresses() ?: return null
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
            priceRub = discountPrice ?: price,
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
            priceRub = discountPrice ?: price,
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
    ): ShopOrder {
        val effectiveAddress = this.deliveryAddress
            ?.takeIf { it.isNotBlank() }
            ?: deliveryAddress
            ?: deliveryAddressId

        val effectivePayment = this.paymentMethod?.let { raw ->
            when (raw.uppercase()) {
                "CARD" -> ShopPaymentMethod.Card
                "SBP" -> ShopPaymentMethod.Sbp
                "ON_DELIVERY" -> ShopPaymentMethod.OnDelivery
                else -> null
            }
        } ?: paymentMethodOverride ?: ShopPaymentMethod.Card

        return ShopOrder(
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
            totalRub = totalAmount,
            deliveryAddress = effectiveAddress,
            paymentMethod = effectivePayment,
        )
    }

    private suspend fun loadCategories(): List<CategoryDto>? =
        when (val response = shopApi.getCategories()) {
            is RemoteResult.Success -> {
                categoriesById = response.data.associate { it.id to it.name }
                categoryIdsByName = response.data.associate { it.name to it.id }
                response.data
            }

            is RemoteResult.Error -> null
        }

    private suspend fun categoryNames(): Map<String, String> {
        if (categoriesById.isEmpty()) loadCategories()
        return categoriesById
    }

    private suspend fun categoryIds(): Map<String, String> {
        if (categoryIdsByName.isEmpty()) loadCategories()
        return categoryIdsByName
    }

    private suspend fun loadAddresses(): List<AddressDto>? =
        when (val response = shopApi.getAddresses()) {
            is RemoteResult.Success -> response.data
            is RemoteResult.Error -> null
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

// M8: сохраняем сырую строку с сервера без Double-конверсии.
internal fun String.toRubString(): String =
    if (contains('.')) this else if (isEmpty()) "0.00" else "$this.00"
