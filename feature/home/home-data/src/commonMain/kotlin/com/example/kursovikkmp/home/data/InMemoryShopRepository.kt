package com.example.kursovikkmp.home.data

import com.example.kursovikkmp.home.domain.ShopCartItem
import com.example.kursovikkmp.home.domain.ShopOrder
import com.example.kursovikkmp.home.domain.ShopOrderStatus
import com.example.kursovikkmp.home.domain.ShopPaymentMethod
import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository

class InMemoryShopRepository : ShopRepository {
    private val cart = mutableMapOf<String, Int>()
    private val createdOrders = mutableListOf<ShopOrder>()
    private var nextOrderNumber = 1043

    override fun getCategories(): List<String> =
        products.map { it.category }.distinct()

    override fun getProducts(): List<ShopProduct> =
        products

    override fun getPopularProducts(limit: Int): List<ShopProduct> =
        products.take(limit)

    override fun getProduct(id: String): ShopProduct? =
        products.firstOrNull { it.id == id }

    override fun getCartItems(): List<ShopCartItem> =
        cart.mapNotNull { (productId, quantity) ->
            getProduct(productId)?.let { product ->
                ShopCartItem(product = product, quantity = quantity)
            }
        }

    override fun getOrders(): List<ShopOrder> =
        createdOrders + initialOrders

    override fun addToCart(productId: String, quantity: Int): Boolean {
        val product = getProduct(productId) ?: return false
        val currentQuantity = cart[productId] ?: 0
        val nextQuantity = (currentQuantity + quantity).coerceAtMost(product.stock)
        cart[productId] = nextQuantity
        return true
    }

    override fun setCartQuantity(productId: String, quantity: Int) {
        val product = getProduct(productId) ?: return
        if (quantity <= 0) {
            cart.remove(productId)
        } else {
            cart[productId] = quantity.coerceAtMost(product.stock)
        }
    }

    override fun checkout(address: String, paymentMethod: ShopPaymentMethod): ShopOrder? {
        if (address.isBlank() || cart.isEmpty()) {
            return null
        }

        val order = ShopOrder(
            number = nextOrderNumber++,
            status = ShopOrderStatus.Created,
            totalRub = getCartItems().sumOf { it.totalRub },
            deliveryAddress = address.trim(),
            paymentMethod = paymentMethod,
        )
        createdOrders.add(0, order)
        cart.clear()
        return order
    }

    companion object {
        private val products = listOf(
            ShopProduct("headphones", "Беспроводные наушники", "Электроника", "Шумоподавление, Bluetooth 5.3, USB-C и до 32 часов работы.", 4_990, 18, 4.7, 186),
            ShopProduct("blender", "Блендер кухонный", "Дом", "Стеклянная чаша, 6 скоростей и режим колки льда.", 6_490, 9, 4.6, 94),
            ShopProduct("watch", "Фитнес-браслет", "Спорт", "Пульс, сон, тренировки и защита от воды.", 3_990, 24, 4.5, 138),
            ShopProduct("backpack", "Детский рюкзак", "Дети", "Легкий рюкзак с ортопедической спинкой.", 2_490, 31, 4.8, 72),
            ShopProduct("lamp", "Настольная лампа", "Дом", "Теплый и холодный свет, диммер и компактная база.", 1_990, 45, 4.4, 61),
        )

        private val initialOrders = listOf(
            ShopOrder(1042, ShopOrderStatus.Delivering, 11_480, "Новосибирск, Красный проспект, 1", ShopPaymentMethod.Card),
            ShopOrder(1038, ShopOrderStatus.Completed, 7_990, "Новосибирск, Красный проспект, 1", ShopPaymentMethod.Sbp),
            ShopOrder(1031, ShopOrderStatus.Cancelled, 2_490, "Новосибирск, Красный проспект, 1", ShopPaymentMethod.OnDelivery),
        )
    }
}
