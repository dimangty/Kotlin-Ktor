package com.example.kursovikkmp.home.data

import com.example.kursovikkmp.home.domain.ShopCartItem
import com.example.kursovikkmp.home.domain.ShopOrder
import com.example.kursovikkmp.home.domain.ShopOrderStatus
import com.example.kursovikkmp.home.domain.ShopPaymentMethod
import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.network.shop.AddCartItemRequest
import com.example.kursovikkmp.network.shop.CreateOrderRequest
import com.example.kursovikkmp.network.shop.OrderDto
import com.example.kursovikkmp.network.shop.ProductDto
import com.example.kursovikkmp.network.shop.ProductSummaryDto
import com.example.kursovikkmp.network.shop.ShopApi
import com.example.kursovikkmp.network.shop.UpdateCartItemRequest
import com.example.kursovikkmp.network.shop.UpsertAddressRequest
import com.example.kursovikkmp.remoteresult.RemoteResult
import kotlinx.coroutines.runBlocking

class BackendShopRepository(
    private val shopApi: ShopApi,
) : ShopRepository {
    private val fallback = InMemoryShopRepository()

    override fun getCategories(): List<String> =
        runBackend {
            when (val response = shopApi.getCategories()) {
                is RemoteResult.Success -> response.data.map { it.name }
                is RemoteResult.Error -> null
            }
        } ?: fallback.getCategories()

    override fun getProducts(): List<ShopProduct> =
        runBackend {
            when (val response = shopApi.getProducts()) {
                is RemoteResult.Success -> response.data.items.map { it.loadFullProduct() }
                is RemoteResult.Error -> null
            }
        } ?: fallback.getProducts()

    override fun getPopularProducts(limit: Int): List<ShopProduct> =
        runBackend {
            when (val response = shopApi.getPopularProducts(limit)) {
                is RemoteResult.Success -> response.data.map { it.loadFullProduct() }
                is RemoteResult.Error -> null
            }
        } ?: fallback.getPopularProducts(limit)

    override fun getProduct(id: String): ShopProduct? =
        runBackend {
            when (val response = shopApi.getProduct(id)) {
                is RemoteResult.Success -> response.data.toDomain()
                is RemoteResult.Error -> null
            }
        } ?: fallback.getProduct(id)

    override fun getCartItems(): List<ShopCartItem> =
        runBackend {
            when (val response = shopApi.getCart()) {
                is RemoteResult.Success ->
                    response.data.items.mapNotNull { item ->
                        getProduct(item.productId)?.let { product ->
                            ShopCartItem(product = product, quantity = item.quantity)
                        }
                    }

                is RemoteResult.Error -> null
            }
        } ?: fallback.getCartItems()

    override fun getOrders(): List<ShopOrder> =
        runBackend {
            when (val response = shopApi.getOrders()) {
                is RemoteResult.Success -> response.data.items.map { it.toDomain() }
                is RemoteResult.Error -> null
            }
        } ?: fallback.getOrders()

    override fun addToCart(productId: String, quantity: Int): Boolean =
        runBackend {
            when (shopApi.addToCart(AddCartItemRequest(productId = productId, quantity = quantity))) {
                is RemoteResult.Success -> true
                is RemoteResult.Error -> null
            }
        } ?: fallback.addToCart(productId, quantity)

    override fun setCartQuantity(productId: String, quantity: Int) {
        val updated = runBackend {
            when {
                quantity <= 0 ->
                    when (shopApi.deleteCartItem(productId)) {
                        is RemoteResult.Success -> true
                        is RemoteResult.Error -> null
                    }

                else ->
                    when (shopApi.updateCartItem(productId, UpdateCartItemRequest(quantity = quantity))) {
                        is RemoteResult.Success -> true
                        is RemoteResult.Error -> null
                    }
            }
        }
        if (updated != true) {
            fallback.setCartQuantity(productId, quantity)
        }
    }

    override fun checkout(address: String, paymentMethod: ShopPaymentMethod): ShopOrder? =
        runBackend {
            if (address.isBlank()) return@runBackend null

            val addressId = when (val addressResponse = shopApi.createAddress(address.toAddressRequest())) {
                is RemoteResult.Success -> addressResponse.data.id
                is RemoteResult.Error -> return@runBackend null
            }

            when (
                val orderResponse = shopApi.createOrder(
                    CreateOrderRequest(
                        deliveryAddressId = addressId,
                        paymentMethod = paymentMethod.toBackend(),
                    ),
                )
            ) {
                is RemoteResult.Success -> orderResponse.data.toDomain()
                is RemoteResult.Error -> null
            }
        } ?: fallback.checkout(address, paymentMethod)

    private fun <T> runBackend(block: suspend () -> T?): T? =
        runCatching {
            runBlocking { block() }
        }.getOrNull()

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

    private fun ProductDto.toDomain(): ShopProduct =
        ShopProduct(
            id = id,
            name = name,
            category = categoryId,
            description = description,
            priceRub = (discountPrice ?: price).toBigDecimal().toInt(),
            stock = stock,
            rating = rating,
            reviews = 0,
        )

    private fun OrderDto.toDomain(): ShopOrder =
        ShopOrder(
            number = number,
            status = when (status) {
                "DELIVERING" -> ShopOrderStatus.Delivering
                "COMPLETED" -> ShopOrderStatus.Completed
                "CANCELLED" -> ShopOrderStatus.Cancelled
                else -> ShopOrderStatus.Created
            },
            totalRub = totalAmount.toBigDecimal().toInt(),
            deliveryAddress = deliveryAddressId,
            paymentMethod = ShopPaymentMethod.Card,
        )

    private fun String.toAddressRequest(): UpsertAddressRequest {
        val normalized = trim()
        return UpsertAddressRequest(
            city = normalized.substringBefore(",").ifBlank { normalized },
            street = normalized.substringAfter(",", "").trim().ifBlank { normalized },
            house = "1",
        )
    }
}

private fun ShopPaymentMethod.toBackend(): String =
    when (this) {
        ShopPaymentMethod.Card -> "CARD"
        ShopPaymentMethod.Sbp -> "SBP"
        ShopPaymentMethod.OnDelivery -> "ON_DELIVERY"
    }
