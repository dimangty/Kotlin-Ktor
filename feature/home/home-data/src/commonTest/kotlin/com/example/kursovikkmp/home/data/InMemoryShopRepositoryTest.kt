package com.example.kursovikkmp.home.data

import com.example.kursovikkmp.home.domain.ShopPaymentMethod
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InMemoryShopRepositoryTest {

    @Test
    fun addToCartCapsQuantityByProductStock() = runBlocking {
        val repository = InMemoryShopRepository()
        val product = repository.getProduct("blender")

        assertNotNull(product)

        val added = repository.addToCart(productId = product.id, quantity = product.stock + 10)

        assertTrue(added)
        assertEquals(product.stock, repository.getCartItems().single().quantity)
    }

    @Test
    fun setCartQuantityRemovesItemWhenQuantityIsZero() = runBlocking {
        val repository = InMemoryShopRepository()
        repository.addToCart(productId = "headphones", quantity = 2)

        repository.setCartQuantity(productId = "headphones", quantity = 0)

        assertTrue(repository.getCartItems().isEmpty())
    }

    @Test
    fun checkoutRequiresAddressAndCartItems() = runBlocking {
        val repository = InMemoryShopRepository()

        assertNull(repository.checkout(address = "Новосибирск", paymentMethod = ShopPaymentMethod.Card))

        repository.addToCart(productId = "headphones", quantity = 1)

        assertNull(repository.checkout(address = "  ", paymentMethod = ShopPaymentMethod.Card))
        assertEquals(1, repository.getCartItems().size)
    }

    @Test
    fun checkoutCreatesNewestOrderWithDeliveryAndPaymentSnapshot() = runBlocking {
        val repository = InMemoryShopRepository()
        repository.addToCart(productId = "headphones", quantity = 2)

        val order = repository.checkout(
            address = "  Новосибирск, Красный проспект, 1  ",
            paymentMethod = ShopPaymentMethod.Sbp,
        )

        assertNotNull(order)
        assertEquals(1043, order.number)
        assertEquals(9_980, order.totalRub)
        assertEquals("Новосибирск, Красный проспект, 1", order.deliveryAddress)
        assertEquals(ShopPaymentMethod.Sbp, order.paymentMethod)
        assertTrue(repository.getCartItems().isEmpty())
        assertEquals(order, repository.getOrders().first())
    }
}
