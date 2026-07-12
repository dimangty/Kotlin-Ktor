package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import java.math.BigDecimal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

private val cartJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/** Сервис корзины: добавление, изменение, удаление позиций и подсчёт итога. */
internal class CartService {
    /** Текущая корзина пользователя. */
    suspend fun getCart(userId: String): CartDto = withContext(Dispatchers.IO) { buildCart(userId) }

    /**
     * Добавляет товар в корзину (или увеличивает количество уже добавленного).
     * Количество не может превышать остаток на складе; цена фиксируется снимком.
     * При заголовке Idempotency-Key повторный запрос возвращает сохранённый ответ.
     */
    suspend fun addCartItem(userId: String, request: AddCartItemRequest, idempotencyKey: String? = null): CartDto = withContext(Dispatchers.IO) {
        if (request.quantity <= 0) {
            throw ApiException(HttpStatusCode.BadRequest, "INVALID_QUANTITY", "Quantity must be positive")
        }
        transaction {
            if (!idempotencyKey.isNullOrBlank()) {
                val cached = IdempotencyKeysTable.selectAll().where {
                    (IdempotencyKeysTable.key eq idempotencyKey) and
                        (IdempotencyKeysTable.userId eq uuidFrom(userId)) and
                        (IdempotencyKeysTable.endpoint eq "POST /cart/items")
                }.forUpdate().singleOrNull()
                if (cached != null) {
                    return@transaction cartJson.decodeFromString<CartDto>(cached[IdempotencyKeysTable.responseBody])
                }
            }
            val product = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(request.productId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            if (!product[ProductsTable.isActive]) {
                throw ApiException(HttpStatusCode.BadRequest, "PRODUCT_INACTIVE", "Product is not available")
            }
            val existing = CartItemsTable.selectAll().where {
                (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(request.productId))
            }.singleOrNull()
            val nextQuantity = (existing?.get(CartItemsTable.quantity) ?: 0) + request.quantity
            if (nextQuantity > product[ProductsTable.stock]) {
                throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "Requested quantity exceeds stock")
            }
            if (existing != null) {
                CartItemsTable.update({
                    (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(request.productId))
                }) {
                    it[CartItemsTable.quantity] = nextQuantity
                    it[CartItemsTable.priceSnapshot] = product[ProductsTable.discountPrice] ?: product[ProductsTable.price]
                }
            } else {
                try {
                    CartItemsTable.insert {
                        it[CartItemsTable.userId] = uuidFrom(userId)
                        it[CartItemsTable.productId] = uuidFrom(request.productId)
                        it[CartItemsTable.quantity] = nextQuantity
                        it[CartItemsTable.priceSnapshot] = product[ProductsTable.discountPrice] ?: product[ProductsTable.price]
                    }
                } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                    // Гонка параллельных вставок одной позиции: другой запрос успел первым —
                    // объединяем количества обновлением существующей строки.
                    val currentRow = CartItemsTable.selectAll().where {
                        (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(request.productId))
                    }.single()
                    val mergedQuantity = currentRow[CartItemsTable.quantity] + request.quantity
                    if (mergedQuantity > product[ProductsTable.stock]) {
                        throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "Requested quantity exceeds stock")
                    }
                    CartItemsTable.update({
                        (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(request.productId))
                    }) {
                        it[CartItemsTable.quantity] = mergedQuantity
                        it[CartItemsTable.priceSnapshot] = product[ProductsTable.discountPrice] ?: product[ProductsTable.price]
                    }
                }
            }
            val result = buildCart(userId)
            if (!idempotencyKey.isNullOrBlank()) {
                IdempotencyKeysTable.insert {
                    it[IdempotencyKeysTable.key] = idempotencyKey
                    it[IdempotencyKeysTable.userId] = uuidFrom(userId)
                    it[IdempotencyKeysTable.endpoint] = "POST /cart/items"
                    it[IdempotencyKeysTable.responseStatus] = 200
                    it[IdempotencyKeysTable.responseBody] = cartJson.encodeToString(result)
                    it[IdempotencyKeysTable.createdAt] = nowInstant()
                }
            }
            result
        }
    }

    /** Задаёт количество позиции; ноль или меньше удаляет позицию из корзины. */
    suspend fun updateCartItem(userId: String, productId: String, request: UpdateCartItemRequest): CartDto = withContext(Dispatchers.IO) {
        transaction {
            if (request.quantity <= 0) {
                CartItemsTable.deleteWhere {
                    (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(productId))
                }
            } else {
                val product = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.forUpdate().singleOrNull()
                    ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
                if (!product[ProductsTable.isActive]) {
                    throw ApiException(HttpStatusCode.BadRequest, "PRODUCT_INACTIVE", "Product is not available")
                }
                if (request.quantity > product[ProductsTable.stock]) {
                    throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "Requested quantity exceeds stock")
                }
                val existing = CartItemsTable.selectAll().where {
                    (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(productId))
                }.singleOrNull()
                if (existing != null) {
                    CartItemsTable.update({
                        (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(productId))
                    }) {
                        it[CartItemsTable.quantity] = request.quantity
                        it[CartItemsTable.priceSnapshot] = product[ProductsTable.discountPrice] ?: product[ProductsTable.price]
                    }
                } else {
                    throw ApiException(HttpStatusCode.NotFound, "CART_ITEM_NOT_FOUND", "Cart item not found")
                }
            }
            buildCart(userId)
        }
    }

    /** Удаляет позицию из корзины. */
    suspend fun removeCartItem(userId: String, productId: String): CartDto = withContext(Dispatchers.IO) {
        transaction {
            CartItemsTable.deleteWhere {
                (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(productId))
            }
            buildCart(userId)
        }
    }

    /** Полностью очищает корзину пользователя. */
    suspend fun clearCart(userId: String) = withContext(Dispatchers.IO) {
        transaction {
            CartItemsTable.deleteWhere { CartItemsTable.userId eq uuidFrom(userId) }
        }
    }

    /**
     * Собирает DTO корзины: позиции удалённых/неактивных товаров помечаются
     * isAvailable=false и не входят в итоговую сумму, но остаются видимыми клиенту.
     */
    private fun buildCart(userId: String): CartDto {
        return transaction {
            val cartRows = CartItemsTable.selectAll().where { CartItemsTable.userId eq uuidFrom(userId) }.toList()
            val productIds = cartRows.map { it[CartItemsTable.productId] }
            val productsById = ProductsTable.selectAll()
                .where { ProductsTable.id inList productIds }
                .associateBy { it[ProductsTable.id] }
            val imagesByProduct = ProductImagesTable.selectAll()
                .where { ProductImagesTable.productId inList productIds }
                .orderBy(ProductImagesTable.sortOrder to SortOrder.ASC)
                .groupBy { it[ProductImagesTable.productId] }
                .mapValues { (_, rows) -> rows.map { productImageUrl(it[ProductImagesTable.url]) } }
            val items = cartRows.map { row ->
                val productId = row[CartItemsTable.productId]
                val product = productsById[productId]
                if (product != null && product[ProductsTable.isActive]) {
                    val name = product[ProductsTable.name]
                    val storedSnapshot = row[CartItemsTable.priceSnapshot]
                    val salePrice = storedSnapshot
                        ?: (product[ProductsTable.discountPrice] ?: product[ProductsTable.price])
                    CartItemDto(productId.toString(), name, row[CartItemsTable.quantity], salePrice, imagesByProduct[productId]?.firstOrNull())
                } else {
                    val name = product?.let { it[ProductsTable.name] } ?: productId.toString()
                    val storedSnapshot = row[CartItemsTable.priceSnapshot]
                    val price = storedSnapshot
                        ?: product?.let { p -> p[ProductsTable.discountPrice] ?: p[ProductsTable.price] }
                        ?: BigDecimal.ZERO
                    CartItemDto(productId.toString(), name, row[CartItemsTable.quantity], price,
                        product?.let { imagesByProduct[productId]?.firstOrNull() }, isAvailable = false)
                }
            }
            val total = items.filter { it.isAvailable }.fold(BigDecimal.ZERO) { sum, item -> sum + item.priceSnapshot * item.quantity.toBigDecimal() }
            CartDto(id = userId, userId = userId, items = items, totalAmount = total, updatedAt = now())
        }
    }
}
