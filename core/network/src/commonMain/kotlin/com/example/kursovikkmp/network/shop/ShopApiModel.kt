package com.example.kursovikkmp.network.shop

import kotlinx.serialization.Serializable

@Serializable
data class CategoryDto(
    val id: String,
    val name: String,
    val parentId: String? = null,
    val iconUrl: String = "",
    val sortOrder: Int = 0,
)

@Serializable
data class ProductSummaryDto(
    val id: String,
    val categoryId: String = "",
    val name: String,
    val description: String = "",
    val price: String,
    val discountPrice: String? = null,
    val stock: Int = 0,
    val rating: Double?,
    val imageUrls: List<String> = emptyList(),
    val reviewsCount: Int = 0,
)

@Serializable
data class ProductDto(
    val id: String,
    val categoryId: String,
    val name: String,
    val description: String,
    val price: String,
    val discountPrice: String? = null,
    val stock: Int,
    val rating: Double?,
    val imageUrls: List<String> = emptyList(),
    val isActive: Boolean = true,
    val reviewsCount: Int = 0,
)

@Serializable
data class PageResponse<T>(
    val items: List<T>,
    val page: Int,
    val size: Int,
    val totalPages: Int,
    val totalItems: Int,
)

@Serializable
data class CartDto(
    val id: String,
    val userId: String,
    val items: List<CartItemDto>,
    val totalAmount: String,
    val updatedAt: String,
)

@Serializable
data class CartItemDto(
    val productId: String,
    val productName: String,
    val quantity: Int,
    val priceSnapshot: String,
    val imageUrl: String? = null,
    val isAvailable: Boolean = true,
)

@Serializable
data class AddCartItemRequest(val productId: String, val quantity: Int)

@Serializable
data class UpdateCartItemRequest(val quantity: Int)

@Serializable
data class UpsertAddressRequest(
    val city: String,
    val street: String,
    val house: String,
    val apartment: String = "",
    val comment: String? = null,
)

@Serializable
data class AddressDto(
    val id: String,
    val userId: String,
    val city: String,
    val street: String,
    val house: String,
    val apartment: String,
    val comment: String? = null,
)

@Serializable
data class CreateOrderRequest(
    val deliveryAddressId: String,
    val paymentMethod: String,
    val comment: String? = null,
)

@Serializable
data class PaymentConfirmResponse(
    val paymentId: String,
    val status: String,
    val paymentUrl: String? = null,
)

@Serializable
data class OrderDto(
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
    val paymentMethod: String? = null,
    val deliveryAddress: String? = null,
)

@Serializable
data class OrderItemDto(
    val productId: String,
    val productName: String,
    val quantity: Int,
    val priceSnapshot: String,
)
