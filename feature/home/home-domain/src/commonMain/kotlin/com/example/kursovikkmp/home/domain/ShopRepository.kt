package com.example.kursovikkmp.home.domain

interface ShopRepository {
    fun getCategories(): List<String>
    fun getProducts(): List<ShopProduct>
    fun getPopularProducts(limit: Int): List<ShopProduct>
    fun getProduct(id: String): ShopProduct?
    fun getCartItems(): List<ShopCartItem>
    fun getOrders(): List<ShopOrder>
    fun addToCart(productId: String, quantity: Int): Boolean
    fun setCartQuantity(productId: String, quantity: Int)
    fun checkout(address: String, paymentMethod: ShopPaymentMethod): ShopOrder?
}
