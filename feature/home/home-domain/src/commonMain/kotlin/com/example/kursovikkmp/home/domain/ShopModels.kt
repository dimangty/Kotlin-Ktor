package com.example.kursovikkmp.home.domain

data class ShopProduct(
    val id: String,
    val name: String,
    val category: String,
    val description: String,
    val priceRub: Int,
    val stock: Int,
    val rating: Double,
    val reviews: Int,
    val imageUrl: String? = null,
)

data class ShopCartItem(
    val product: ShopProduct,
    val quantity: Int,
) {
    val totalRub: Int get() = product.priceRub * quantity
}

enum class ShopPaymentMethod {
    Card,
    Sbp,
    OnDelivery,
}

enum class ShopOrderStatus {
    Created,
    Delivering,
    Completed,
    Cancelled,
}

data class ShopOrder(
    val number: Int,
    val status: ShopOrderStatus,
    val totalRub: Int,
    val deliveryAddress: String,
    val paymentMethod: ShopPaymentMethod,
)
