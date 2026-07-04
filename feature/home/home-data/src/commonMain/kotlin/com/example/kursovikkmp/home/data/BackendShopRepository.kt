package com.example.kursovikkmp.home.data

import com.example.kursovikkmp.home.domain.ShopCartItem
import com.example.kursovikkmp.home.domain.ShopOrder
import com.example.kursovikkmp.home.domain.ShopOrderStatus
import com.example.kursovikkmp.home.domain.ShopPaymentMethod
import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.NetworkSettings
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable

class BackendShopRepository(
    private val httpClient: HttpClient,
    private val networkSettings: NetworkSettings,
    private val backendSession: BackendSession,
) : ShopRepository {
    private val fallback = InMemoryShopRepository()

    override fun getCategories(): List<String> =
        runBackend { httpClient.get(networkSettings.categoriesUrl).body<List<CategoryDto>>().map { it.name } }
            ?: fallback.getCategories()

    override fun getProducts(): List<ShopProduct> =
        runBackend {
            httpClient.get(networkSettings.productsUrl).body<PageResponse<ProductSummaryDto>>().items.map { it.loadFullProduct() }
        }
            ?: fallback.getProducts()

    override fun getPopularProducts(limit: Int): List<ShopProduct> =
        runBackend {
            httpClient.get("${networkSettings.productsUrl}/popular?limit=$limit").body<List<ProductSummaryDto>>().map { it.loadFullProduct() }
        } ?: fallback.getPopularProducts(limit)

    override fun getProduct(id: String): ShopProduct? =
        runBackend { httpClient.get("${networkSettings.productsUrl}/$id").body<ProductDto>().toDomain() }
            ?: fallback.getProduct(id)

    override fun getCartItems(): List<ShopCartItem> =
        runBackend {
            httpClient.get(networkSettings.cartUrl) { bearer() }
                .body<CartDto>()
                .items
                .mapNotNull { item ->
                    getProduct(item.productId)?.let { product ->
                        ShopCartItem(product = product, quantity = item.quantity)
                    }
                }
        } ?: fallback.getCartItems()

    override fun getOrders(): List<ShopOrder> =
        runBackend {
            httpClient.get(networkSettings.ordersUrl) { bearer() }
                .body<PageResponse<OrderDto>>()
                .items
                .map { it.toDomain() }
        } ?: fallback.getOrders()

    override fun addToCart(productId: String, quantity: Int): Boolean =
        runBackend {
            val response = httpClient.post("${networkSettings.cartUrl}/items") {
                bearer()
                contentType(ContentType.Application.Json)
                setBody(AddCartItemRequest(productId = productId, quantity = quantity))
            }
            response.status.value in 200..299
        } ?: fallback.addToCart(productId, quantity)

    override fun setCartQuantity(productId: String, quantity: Int) {
        val updated = runBackend {
            if (quantity <= 0) {
                httpClient.delete("${networkSettings.cartUrl}/items/$productId") { bearer() }
            } else {
                httpClient.patch("${networkSettings.cartUrl}/items/$productId") {
                    bearer()
                    contentType(ContentType.Application.Json)
                    setBody(UpdateCartItemRequest(quantity = quantity))
                }
            }.status.value in 200..299
        }
        if (updated != true) {
            fallback.setCartQuantity(productId, quantity)
        }
    }

    override fun checkout(address: String, paymentMethod: ShopPaymentMethod): ShopOrder? =
        runBackend {
            if (address.isBlank()) return@runBackend null
            val addressId = createAddress(address)
            val order = httpClient.post(networkSettings.ordersUrl) {
                bearer()
                contentType(ContentType.Application.Json)
                setBody(
                    CreateOrderRequest(
                        deliveryAddressId = addressId,
                        paymentMethod = paymentMethod.toBackend(),
                    ),
                )
            }.body<OrderDto>()
            order.toDomain()
        } ?: fallback.checkout(address, paymentMethod)

    private suspend fun createAddress(address: String): String {
        val normalized = address.trim()
        val response = httpClient.post(networkSettings.addressesUrl) {
            bearer()
            contentType(ContentType.Application.Json)
            setBody(
                UpsertAddressRequest(
                    city = normalized.substringBefore(",").ifBlank { normalized },
                    street = normalized.substringAfter(",", "").trim().ifBlank { normalized },
                    house = "1",
                ),
            )
        }.body<AddressDto>()
        return response.id
    }

    private fun <T> runBackend(block: suspend () -> T): T? =
        runCatching {
            runBlocking { block() }
        }.getOrNull()

    private suspend fun ProductSummaryDto.loadFullProduct(): ShopProduct =
        runCatching { httpClient.get("${networkSettings.productsUrl}/$id").body<ProductDto>().toDomain() }
            .getOrElse { toDomain() }

    private fun io.ktor.client.request.HttpRequestBuilder.bearer() {
        header(HttpHeaders.Authorization, "Bearer ${backendSession.accessToken}")
    }
}

@Serializable
private data class CategoryDto(val id: String, val name: String, val parentId: String? = null, val iconUrl: String = "", val sortOrder: Int = 0)

@Serializable
private data class ProductSummaryDto(
    val id: String,
    val name: String,
    val price: String,
    val discountPrice: String? = null,
    val rating: Double,
    val imageUrls: List<String> = emptyList(),
) {
    fun toDomain(): ShopProduct =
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
}

@Serializable
private data class ProductDto(
    val id: String,
    val categoryId: String,
    val name: String,
    val description: String,
    val price: String,
    val discountPrice: String? = null,
    val stock: Int,
    val rating: Double,
    val imageUrls: List<String> = emptyList(),
    val isActive: Boolean = true,
) {
    fun toDomain(): ShopProduct =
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
}

@Serializable
private data class PageResponse<T>(val items: List<T>, val page: Int, val size: Int, val totalPages: Int, val totalItems: Int)

@Serializable
private data class CartDto(val id: String, val userId: String, val items: List<CartItemDto>, val totalAmount: String, val updatedAt: String)

@Serializable
private data class CartItemDto(val productId: String, val productName: String, val quantity: Int, val priceSnapshot: String, val imageUrl: String? = null)

@Serializable
private data class AddCartItemRequest(val productId: String, val quantity: Int)

@Serializable
private data class UpdateCartItemRequest(val quantity: Int)

@Serializable
private data class UpsertAddressRequest(val city: String, val street: String, val house: String, val apartment: String = "", val comment: String? = null)

@Serializable
private data class AddressDto(val id: String, val userId: String, val city: String, val street: String, val house: String, val apartment: String, val comment: String? = null)

@Serializable
private data class CreateOrderRequest(val deliveryAddressId: String, val paymentMethod: String, val comment: String? = null)

@Serializable
private data class OrderDto(
    val id: String,
    val number: Int,
    val userId: String,
    val status: String,
    val items: List<OrderItemDto>,
    val totalAmount: String,
    val deliveryAddressId: String,
    val paymentId: String? = null,
    val createdAt: String,
    val comment: String? = null,
) {
    fun toDomain(): ShopOrder =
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
}

@Serializable
private data class OrderItemDto(val productId: String, val productName: String, val quantity: Int, val priceSnapshot: String)

private fun ShopPaymentMethod.toBackend(): String =
    when (this) {
        ShopPaymentMethod.Card -> "CARD"
        ShopPaymentMethod.Sbp -> "SBP"
        ShopPaymentMethod.OnDelivery -> "ON_DELIVERY"
    }
