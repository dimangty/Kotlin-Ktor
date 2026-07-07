package com.example.kursovikkmp.home.domain

data class ShopProduct(
    val id: String,
    val name: String,
    val category: String,
    val description: String,
    val priceRub: Double,
    val stock: Int,
    val rating: Double,
    val reviews: Int,
    val imageUrl: String? = null,
)

data class ShopCartItem(
    val product: ShopProduct,
    val quantity: Int,
    val serverTotalRub: Double? = null,
) {
    val totalRub: Double get() = serverTotalRub ?: product.priceRub * quantity
}

enum class ShopPaymentMethod {
    Card,
    Sbp,
    OnDelivery,
}

enum class ShopOrderStatus {
    Created,
    Paid,
    Assembling,
    Delivering,
    Completed,
    Cancelled,
}

data class ShopOrder(
    val number: Int,
    val status: ShopOrderStatus,
    val totalRub: Double,
    val deliveryAddress: String,
    val paymentMethod: ShopPaymentMethod,
)
