package com.example.kursovikkmp.home.domain

data class ShopProduct(
    val id: String,
    val name: String,
    val category: String,
    val description: String,
    val priceRub: String,
    val stock: Int,
    val rating: Double,
    val reviews: Int,
    val imageUrl: String? = null,
)

data class ShopCartItem(
    val product: ShopProduct,
    val quantity: Int,
    val serverTotalRub: String? = null,
) {
    val totalRub: String get() {
        if (serverTotalRub != null) return serverTotalRub
        val parts = product.priceRub.split(".")
        val rub = parts[0].toLongOrNull() ?: 0L
        val kop = parts.getOrElse(1) { "0" }.padEnd(2, '0').take(2).toLongOrNull() ?: 0L
        val totalKopecks = (rub * 100 + kop) * quantity
        val totalRub = totalKopecks / 100
        val totalKop = (totalKopecks % 100).toString().padStart(2, '0')
        return "$totalRub.$totalKop"
    }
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
    val totalRub: String,
    val deliveryAddress: String,
    val paymentMethod: ShopPaymentMethod,
)

sealed class ShopCheckoutResult {
    data class Success(val order: ShopOrder) : ShopCheckoutResult()
    data class Error(val errorCode: String?, val details: Map<String, String>?) : ShopCheckoutResult()
}
