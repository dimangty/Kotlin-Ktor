package com.example.kursovikkmp.home.domain

interface ShopRepository {
    suspend fun getCategories(): List<String>
    suspend fun getProducts(query: String = "", category: String? = null): List<ShopProduct>
    suspend fun getPopularProducts(limit: Int): List<ShopProduct>
    suspend fun getProduct(id: String): ShopProduct?
    suspend fun getCartItems(): List<ShopCartItem>
    suspend fun getOrders(): List<ShopOrder>
    suspend fun addToCart(productId: String, quantity: Int): Boolean
    suspend fun setCartQuantity(productId: String, quantity: Int): Boolean
    suspend fun checkout(address: String, paymentMethod: ShopPaymentMethod): ShopOrder?
}
