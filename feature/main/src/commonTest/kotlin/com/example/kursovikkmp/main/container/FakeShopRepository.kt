package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.home.domain.ShopCartItem
import com.example.kursovikkmp.home.domain.ShopCheckoutResult
import com.example.kursovikkmp.home.domain.ShopOrder
import com.example.kursovikkmp.home.domain.ShopPaymentMethod
import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository

class FakeShopRepository : ShopRepository {

    var categories: List<String>? = listOf("Category1", "Category2")
    var products: Pair<List<ShopProduct>, Int>? = Pair(emptyList(), 0)
    var popularProducts: List<ShopProduct>? = null
    var product: ShopProduct? = null
    var cartItems: Pair<List<ShopCartItem>, String?>? = null
    var orders: Pair<List<ShopOrder>, Int>? = Pair(emptyList(), 0)
    var addToCartResult: Boolean = true
    var setCartQuantityResult: Boolean = true
    var checkoutResult: ShopCheckoutResult = ShopCheckoutResult.Error(null, null)

    val addToCartCalls = mutableListOf<Pair<String, Int>>()
    val setCartQuantityCalls = mutableListOf<Pair<String, Int>>()
    val checkoutCalls = mutableListOf<CheckoutCallParams>()
    val getProductsCalls = mutableListOf<GetProductsCallParams>()
    val searchQueries = mutableListOf<String>()

    data class CheckoutCallParams(
        val city: String,
        val street: String,
        val house: String,
        val apartment: String,
        val paymentMethod: ShopPaymentMethod,
    )

    data class GetProductsCallParams(
        val query: String,
        val category: String?,
        val page: Int,
        val size: Int,
        val sort: String?,
    )

    override suspend fun getCategories(): List<String>? = categories

    override suspend fun getProducts(
        query: String,
        category: String?,
        page: Int,
        size: Int,
        sort: String?,
    ): Pair<List<ShopProduct>, Int>? {
        getProductsCalls.add(GetProductsCallParams(query, category, page, size, sort))
        searchQueries.add(query)
        return products
    }

    override suspend fun getPopularProducts(limit: Int): List<ShopProduct>? = popularProducts

    override suspend fun getProduct(id: String): ShopProduct? = product

    override suspend fun getCartItems(): Pair<List<ShopCartItem>, String?>? = cartItems

    override suspend fun getOrders(page: Int, size: Int): Pair<List<ShopOrder>, Int>? = orders

    override suspend fun addToCart(productId: String, quantity: Int): Boolean {
        addToCartCalls.add(productId to quantity)
        return addToCartResult
    }

    override suspend fun setCartQuantity(productId: String, quantity: Int): Boolean {
        setCartQuantityCalls.add(productId to quantity)
        return setCartQuantityResult
    }

    override suspend fun checkout(
        city: String,
        street: String,
        house: String,
        apartment: String,
        paymentMethod: ShopPaymentMethod,
    ): ShopCheckoutResult {
        checkoutCalls.add(CheckoutCallParams(city, street, house, apartment, paymentMethod))
        return checkoutResult
    }
}

internal fun sampleShopProduct(
    id: String = "1",
    name: String = "Test Product",
    category: String = "Category1",
    priceRub: String = "100.00",
    stock: Int = 10,
    rating: Double = 4.5,
    reviews: Int = 20,
): ShopProduct = ShopProduct(
    id = id,
    name = name,
    category = category,
    description = "Test description",
    priceRub = priceRub,
    stock = stock,
    rating = rating,
    reviews = reviews,
    imageUrl = null,
)

internal fun sampleShopCartItem(
    productId: String = "1",
    productName: String = "Test Product",
    priceRub: String = "100.00",
    quantity: Int = 1,
    serverTotalRub: String? = null,
): ShopCartItem = ShopCartItem(
    product = sampleShopProduct(id = productId, name = productName, priceRub = priceRub),
    quantity = quantity,
    serverTotalRub = serverTotalRub,
)
