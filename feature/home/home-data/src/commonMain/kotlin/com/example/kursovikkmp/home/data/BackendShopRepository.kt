package com.example.kursovikkmp.home.data

import com.example.kursovikkmp.home.domain.ShopCartItem
import com.example.kursovikkmp.home.domain.ShopOrder
import com.example.kursovikkmp.home.domain.ShopOrderStatus
import com.example.kursovikkmp.home.domain.ShopPaymentMethod
import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.network.shop.AddCartItemRequest
import com.example.kursovikkmp.network.shop.AddressDto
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
            is RemoteResult.Success -> response.data.items.map { it.loadFullProduct() }
            is RemoteResult.Error -> emptyList()
        }
    }

    override suspend fun getPopularProducts(limit: Int): List<ShopProduct> =
        when (val response = shopApi.getPopularProducts(limit)) {
            is RemoteResult.Success -> response.data.map { it.loadFullProduct() }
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
                        ShopCartItem(product = product, quantity = item.quantity)
                    }
                }

            is RemoteResult.Error -> emptyList()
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

    override suspend fun checkout(address: String, paymentMethod: ShopPaymentMethod): ShopOrder? {
        if (address.isBlank()) return null

        val addressId = when (val addressResponse = shopApi.createAddress(address.toAddressRequest())) {
            is RemoteResult.Success -> addressResponse.data.id
            is RemoteResult.Error -> return null
        }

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
                return null
            }
        }

        return order.toDomain(deliveryAddress = address.trim(), paymentMethodOverride = paymentMethod)
    }

    private suspend fun ProductSummaryDto.loadFullProduct(): ShopProduct =
        when (val response = shopApi.getProduct(id)) {
            is RemoteResult.Success -> response.data.toDomain()
            is RemoteResult.Error -> toDomain()
        }

    private fun ProductSummaryDto.toDomain(): ShopProduct =
        ShopProduct(
            id = id,
            name = name,
            category = "",
            description = "",
            priceRub = (discountPrice ?: price).toBigDecimal().toInt(),
            stock = 1,
            rating = rating,
            reviews = 0,
        )

    private suspend fun ProductDto.toDomain(): ShopProduct =
        ShopProduct(
            id = id,
            name = name,
            category = categoryNames()[categoryId] ?: categoryId,
            description = description,
            priceRub = (discountPrice ?: price).toBigDecimal().toInt(),
            stock = stock,
            rating = rating,
            reviews = 0,
        )

    private suspend fun OrderDto.toDomain(
        deliveryAddress: String? = null,
        paymentMethodOverride: ShopPaymentMethod? = null,
    ): ShopOrder =
        ShopOrder(
            number = number,
            status = when (status) {
                "DELIVERING" -> ShopOrderStatus.Delivering
                "COMPLETED" -> ShopOrderStatus.Completed
                "CANCELLED" -> ShopOrderStatus.Cancelled
                else -> ShopOrderStatus.Created
            },
            totalRub = totalAmount.toBigDecimal().toInt(),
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

    private fun String.toAddressRequest(): UpsertAddressRequest {
        val normalized = trim()
        return UpsertAddressRequest(
            city = normalized.substringBefore(",").ifBlank { normalized },
            street = normalized.substringAfter(",", "").trim().ifBlank { normalized },
            house = "1",
        )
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
