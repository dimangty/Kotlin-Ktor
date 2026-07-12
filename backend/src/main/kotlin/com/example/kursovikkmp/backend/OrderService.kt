package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import java.math.BigDecimal
import java.sql.SQLException
import java.time.Instant
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import org.jetbrains.exposed.sql.SqlExpressionBuilder.coalesce
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.innerJoin
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

private val orderJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/**
 * Сервис заказов: оформление заказа из корзины, просмотр, отмена,
 * переходы статусов и фоновая отмена просроченных заказов.
 */
internal class OrderService(private val paymentGateway: PaymentGatewayClient) {
    /**
     * Оформляет заказ из корзины пользователя в одной транзакции:
     * проверяет адрес, наличие и активность товаров, списывает остатки,
     * создаёт заказ с позициями и платёж в статусе PENDING, очищает корзину.
     * При наличии заголовка Idempotency-Key повторный запрос с тем же ключом
     * возвращает сохранённый ответ, а не создаёт новый заказ.
     * Товары блокируются в отсортированном порядке — так исключаются взаимные
     * блокировки (deadlock) при параллельном оформлении заказов.
     */
    suspend fun createOrder(userId: String, request: CreateOrderRequest, idempotencyKey: String? = null): OrderDto = withContext(Dispatchers.IO) {
        transaction {
            // Если такой ключ уже обработан — возвращаем закэшированный ответ.
            if (!idempotencyKey.isNullOrBlank()) {
                val cached = IdempotencyKeysTable.selectAll().where {
                    (IdempotencyKeysTable.key eq idempotencyKey) and
                        (IdempotencyKeysTable.userId eq uuidFrom(userId)) and
                        (IdempotencyKeysTable.endpoint eq "POST /orders")
                }.forUpdate().singleOrNull()
                if (cached != null) {
                    return@transaction orderJson.decodeFromString<OrderDto>(cached[IdempotencyKeysTable.responseBody])
                }
            }

            // SAVEPOINT нужен, чтобы при гонке двух запросов с одним Idempotency-Key
            // откатить только вставки этого блока и вернуть ответ победившего запроса.
            exec("SAVEPOINT create_order")
            try {
                val cartItems = CartItemsTable.selectAll().where { CartItemsTable.userId eq uuidFrom(userId) }.forUpdate().toList()
                if (cartItems.isEmpty()) {
                    throw ApiException(HttpStatusCode.BadRequest, "CART_IS_EMPTY", "Cart is empty")
                }
                val address = AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(request.deliveryAddressId) }.singleOrNull()
                    ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
                if (address[AddressesTable.userId].toString() != userId) {
                    throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
                }

                val sortedProductIds = cartItems.map { it[CartItemsTable.productId] }.distinct()
                    .sortedBy { it.toString() }
                val productsById = LinkedHashMap<java.util.UUID, org.jetbrains.exposed.sql.ResultRow>()
                sortedProductIds.forEach { pid ->
                    val productRow = ProductsTable.selectAll().where { ProductsTable.id eq pid }.forUpdate().singleOrNull()
                        ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
                    if (!productRow[ProductsTable.isActive]) {
                        throw ApiException(HttpStatusCode.BadRequest, "PRODUCT_INACTIVE", "Product is not available")
                    }
                    productsById[pid] = productRow
                }

                // Цена фиксируется на момент заказа (снимок): скидочная, если она задана.
                val orderItems = mutableListOf<OrderItemDto>()
                val outOfStockItems = mutableListOf<String>()
                cartItems.forEach { row ->
                    val productId = row[CartItemsTable.productId]
                    val productRow = productsById[productId]
                        ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
                    val stock = productRow[ProductsTable.stock]
                    val quantity = row[CartItemsTable.quantity]
                    if (stock < quantity) {
                        outOfStockItems.add(productId.toString())
                    } else {
                        val price = productRow[ProductsTable.discountPrice] ?: productRow[ProductsTable.price]
                        orderItems.add(OrderItemDto(productId.toString(), productRow[ProductsTable.name], quantity, price))
                    }
                }
                if (outOfStockItems.isNotEmpty()) {
                    throw ApiException(
                        HttpStatusCode.Conflict,
                        "OUT_OF_STOCK",
                        "Some items are out of stock",
                        mapOf("items" to outOfStockItems.joinToString(",")),
                    )
                }
                orderItems.forEach { item ->
                    val productId = item.productId
                    val productRow = productsById[uuidFrom(productId)]
                        ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
                    val stock = productRow[ProductsTable.stock]
                    val quantity = item.quantity
                    ProductsTable.update({ ProductsTable.id eq uuidFrom(productId) }) {
                        it[ProductsTable.stock] = stock - quantity
                    }
                }

                val orderId = uuid()
                val paymentId = uuid()
                val total = orderItems.fold(BigDecimal.ZERO) { sum, item -> sum + item.priceSnapshot * item.quantity.toBigDecimal() }
                // Человекочитаемый номер заказа берётся из последовательности БД.
                val orderNumber = exec("SELECT NEXTVAL('order_number_seq')") { rs ->
                    rs.next()
                    rs.getInt(1)
                } ?: throw ApiException(HttpStatusCode.InternalServerError, "INTERNAL_ERROR", "Failed to generate order number")
                // Адрес доставки сохраняется текстовым снимком: последующее изменение
                // или удаление адреса не должно менять историю заказов.
                val addressSnapshot = buildString {
                    append(address[AddressesTable.city])
                    append(", ")
                    append(address[AddressesTable.street])
                    append(", ")
                    append(address[AddressesTable.house])
                    if (address[AddressesTable.apartment].isNotBlank()) {
                        append(", кв. ")
                        append(address[AddressesTable.apartment])
                    }
                }
                OrdersTable.insert {
                    it[OrdersTable.id] = uuidFrom(orderId)
                    it[OrdersTable.number] = orderNumber
                    it[OrdersTable.userId] = uuidFrom(userId)
                    it[OrdersTable.status] = OrderStatus.CREATED.name
                    it[OrdersTable.totalAmount] = total
                    it[OrdersTable.deliveryAddressId] = uuidFrom(request.deliveryAddressId)
                    it[OrdersTable.deliveryAddressSnapshot] = addressSnapshot
                    it[OrdersTable.paymentId] = null
                    it[OrdersTable.createdAt] = nowInstant()
                    it[OrdersTable.comment] = request.comment
                }
                orderItems.forEach { item ->
                    OrderItemsTable.insert {
                        it[OrderItemsTable.orderId] = uuidFrom(orderId)
                        it[OrderItemsTable.productId] = uuidFrom(item.productId)
                        it[OrderItemsTable.productName] = item.productName
                        it[OrderItemsTable.quantity] = item.quantity
                        it[OrderItemsTable.priceSnapshot] = item.priceSnapshot
                    }
                }
                PaymentsTable.insert {
                    it[PaymentsTable.id] = uuidFrom(paymentId)
                    it[PaymentsTable.orderId] = uuidFrom(orderId)
                    it[PaymentsTable.userId] = uuidFrom(userId)
                    it[PaymentsTable.method] = request.paymentMethod.name
                    it[PaymentsTable.status] = PaymentStatus.PENDING.name
                    it[PaymentsTable.amount] = total
                    it[PaymentsTable.transactionId] = null
                }
                OrdersTable.update({ OrdersTable.id eq uuidFrom(orderId) }) {
                    it[OrdersTable.paymentId] = uuidFrom(paymentId)
                }
                CartItemsTable.deleteWhere { CartItemsTable.userId eq uuidFrom(userId) }
                val orderDto = OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.single().toOrderDto()
                if (!idempotencyKey.isNullOrBlank()) {
                    IdempotencyKeysTable.insert {
                        it[IdempotencyKeysTable.key] = idempotencyKey
                        it[IdempotencyKeysTable.userId] = uuidFrom(userId)
                        it[IdempotencyKeysTable.endpoint] = "POST /orders"
                        it[IdempotencyKeysTable.responseStatus] = 201
                        it[IdempotencyKeysTable.responseBody] = orderJson.encodeToString(orderDto)
                        it[IdempotencyKeysTable.createdAt] = nowInstant()
                    }
                }
                exec("RELEASE SAVEPOINT create_order")
                orderDto
            } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                // 23505 — нарушение уникальности ключа идемпотентности: параллельный запрос
                // успел создать заказ первым; откатываемся к SAVEPOINT и отдаём его ответ.
                val sqlState = (e.cause as? SQLException)?.sqlState
                if (sqlState == "23505") {
                    if (idempotencyKey.isNullOrBlank()) throw e
                    exec("ROLLBACK TO SAVEPOINT create_order")
                    val cached = IdempotencyKeysTable.selectAll().where {
                        (IdempotencyKeysTable.key eq idempotencyKey) and
                            (IdempotencyKeysTable.userId eq uuidFrom(userId)) and
                            (IdempotencyKeysTable.endpoint eq "POST /orders")
                    }.singleOrNull()
                    if (cached != null) {
                        return@transaction orderJson.decodeFromString<OrderDto>(cached[IdempotencyKeysTable.responseBody])
                    }
                    throw e
                }
                throw e
            }
        }
    }

    /** Постраничный список заказов пользователя, опционально с фильтром по статусу. */
    suspend fun listOrders(userId: String, page: Int, size: Int, status: String?): PageResponse<OrderDto> = withContext(Dispatchers.IO) {
        transaction {
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            val statusFilter = status?.let { runCatching { OrderStatus.valueOf(it) }.getOrNull() }
            var query = OrdersTable.selectAll().where { OrdersTable.userId eq uuidFrom(userId) }
            if (statusFilter != null) {
                query = query.andWhere { OrdersTable.status eq statusFilter.name }
            }
            val totalItems = query.count()
            val sorted = query.orderBy(OrdersTable.createdAt to SortOrder.DESC)
            val rows = sorted.limit(safeSize).offset((safePage * safeSize).toLong()).toList()
            val items = rows.toOrderDtos()
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    /** Возвращает заказ; чужой заказ недоступен (403 ORDER_FORBIDDEN). */
    suspend fun getOrder(userId: String, orderId: String): OrderDto = withContext(Dispatchers.IO) {
        transaction {
            val row = OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ORDER_NOT_FOUND", "Order not found")
            if (row[OrdersTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "ORDER_FORBIDDEN", "Order belongs to another user")
            }
            row.toOrderDto()
        }
    }

    /**
     * Отмена заказа пользователем. Разрешена только в статусах CREATED и PAID.
     * Остатки товаров возвращаются на склад; связанный платёж отменяется
     * или возвращается через шлюз уже после фиксации транзакции БД.
     */
    suspend fun cancelOrder(userId: String, orderId: String): OrderDto = withContext(Dispatchers.IO) {
        val paymentInfo = transaction {
            val row = OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ORDER_NOT_FOUND", "Order not found")
            if (row[OrdersTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "ORDER_FORBIDDEN", "Order belongs to another user")
            }
            val currentStatus = OrderStatus.valueOf(row[OrdersTable.status])
            if (currentStatus != OrderStatus.CREATED && currentStatus != OrderStatus.PAID) {
                throw ApiException(HttpStatusCode.Conflict, "CANCEL_NOT_ALLOWED", "Order cannot be cancelled")
            }
            val updated = OrdersTable.update({
                (OrdersTable.id eq uuidFrom(orderId)) and
                    (OrdersTable.status inList listOf(OrderStatus.CREATED.name, OrderStatus.PAID.name))
            }) {
                it[OrdersTable.status] = OrderStatus.CANCELLED.name
            }
            if (updated == 0) {
                throw ApiException(HttpStatusCode.Conflict, "CANCEL_NOT_ALLOWED", "Order cannot be cancelled")
            }
            returnOrderStock(orderId)
            val paymentId = row[OrdersTable.paymentId]
            val info = if (paymentId != null) {
                val paymentRow = PaymentsTable.selectAll().where { PaymentsTable.id eq paymentId }.singleOrNull()
                if (paymentRow != null) {
                    Triple(paymentId, PaymentStatus.valueOf(paymentRow[PaymentsTable.status]), paymentRow[PaymentsTable.amount])
                } else null
            } else null
            Pair(OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.single().toOrderDto(), info)
        }
        paymentInfo.second?.let { (paymentId, status, amount) ->
            finalizePaymentOnCancel(paymentId, status, amount)
        }
        paymentInfo.first
    }

    /**
     * Административный перевод заказа по цепочке статусов
     * PAID → ASSEMBLING → DELIVERING → COMPLETED; любые другие переходы запрещены.
     */
    suspend fun transitionOrderStatus(orderId: String, newStatus: OrderStatus): OrderDto = withContext(Dispatchers.IO) {
        transaction {
            val row = OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ORDER_NOT_FOUND", "Order not found")
            val currentStatus = OrderStatus.valueOf(row[OrdersTable.status])
            val allowedNext = when (currentStatus) {
                OrderStatus.PAID -> OrderStatus.ASSEMBLING
                OrderStatus.ASSEMBLING -> OrderStatus.DELIVERING
                OrderStatus.DELIVERING -> OrderStatus.COMPLETED
                else -> null
            }
            if (newStatus != allowedNext) {
                throw ApiException(HttpStatusCode.Conflict, "INVALID_STATUS_TRANSITION", "Cannot transition from $currentStatus to $newStatus")
            }
            OrdersTable.update({ OrdersTable.id eq uuidFrom(orderId) }) {
                it[OrdersTable.status] = newStatus.name
            }
            OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.single().toOrderDto()
        }
    }

    /**
     * Фоновая отмена просроченных заказов. Заказы с неоплаченным платежом (PENDING)
     * отменяются после [pendingOlderThanMinutes] минут, с авторизованным (AUTHORIZED) —
     * после [authorizedOlderThanMinutes]. Возвращает число отменённых заказов.
     * Обращения к платёжному шлюзу откладываются и выполняются после коммита транзакции,
     * чтобы не держать блокировки строк во время сетевых вызовов.
     */
    suspend fun cancelExpiredOrders(pendingOlderThanMinutes: Int, authorizedOlderThanMinutes: Int): Int = withContext(Dispatchers.IO) {
        var cancelled = 0
        val gatewayCalls = mutableListOf<suspend () -> Unit>()
        transaction {
            val pendingCutoff = Instant.now().minusSeconds(pendingOlderThanMinutes * 60L)
            val pendingExpired = (OrdersTable innerJoin PaymentsTable)
                .selectAll()
                .where {
                    (OrdersTable.status eq OrderStatus.CREATED.name) and
                        (OrdersTable.createdAt less pendingCutoff) and
                        (PaymentsTable.status eq PaymentStatus.PENDING.name)
                }
                .forUpdate()
                .toList()
            pendingExpired.forEach { row ->
                val orderId = row[OrdersTable.id]
                OrdersTable.update({ OrdersTable.id eq orderId }) {
                    it[OrdersTable.status] = OrderStatus.CANCELLED.name
                }
                returnOrderStock(orderId.toString())
                row[OrdersTable.paymentId]?.let { paymentId ->
                    PaymentsTable.update({ PaymentsTable.id eq paymentId }) {
                        it[PaymentsTable.status] = PaymentStatus.CANCELLED.name
                    }
                }
                cancelled++
            }

            val authorizedCutoff = Instant.now().minusSeconds(authorizedOlderThanMinutes * 60L)
            val authorizedExpired = (OrdersTable innerJoin PaymentsTable)
                .selectAll()
                .where {
                    (OrdersTable.status eq OrderStatus.CREATED.name) and
                        (OrdersTable.createdAt less authorizedCutoff) and
                        (PaymentsTable.status eq PaymentStatus.AUTHORIZED.name)
                }
                .forUpdate()
                .toList()
            authorizedExpired.forEach { row ->
                val orderId = row[OrdersTable.id]
                OrdersTable.update({ OrdersTable.id eq orderId }) {
                    it[OrdersTable.status] = OrderStatus.CANCELLED.name
                }
                returnOrderStock(orderId.toString())
                row[OrdersTable.paymentId]?.let { paymentId ->
                    val amount = row[PaymentsTable.amount]
                    gatewayCalls.add { finalizePaymentOnCancel(paymentId, PaymentStatus.AUTHORIZED, amount) }
                }
                cancelled++
            }
        }
        gatewayCalls.forEach { it.invoke() }
        cancelled
    }

    /**
     * Завершает платёж отменяемого заказа в зависимости от его состояния:
     * AUTHORIZED — снятие авторизации (void), CAPTURED — возврат средств (refund),
     * PENDING — простая отмена. При неудачном ответе шлюза платёж помечается
     * REFUND_PENDING для последующей ручной обработки.
     */
    private suspend fun finalizePaymentOnCancel(paymentId: java.util.UUID, paymentStatus: PaymentStatus, amount: java.math.BigDecimal) {
        when (paymentStatus) {
            PaymentStatus.AUTHORIZED -> {
                val success = paymentGateway.void(paymentId.toString())
                transaction {
                    val nextStatus = if (success) PaymentStatus.REFUNDED else PaymentStatus.REFUND_PENDING
                    PaymentsTable.update({ PaymentsTable.id eq paymentId }) {
                        it[PaymentsTable.status] = nextStatus.name
                    }
                }
            }
            PaymentStatus.CAPTURED -> {
                val success = paymentGateway.refund(paymentId.toString(), amount)
                transaction {
                    val nextStatus = if (success) PaymentStatus.REFUNDED else PaymentStatus.REFUND_PENDING
                    PaymentsTable.update({ PaymentsTable.id eq paymentId }) {
                        it[PaymentsTable.status] = nextStatus.name
                    }
                }
            }
            PaymentStatus.PENDING -> {
                transaction {
                    PaymentsTable.update({ PaymentsTable.id eq paymentId }) {
                        it[PaymentsTable.status] = PaymentStatus.CANCELLED.name
                    }
                }
            }
            else -> return
        }
    }

    /** Возвращает остатки товаров заказа на склад. Вызывается внутри открытой транзакции. */
    fun returnOrderStock(orderId: String) {
        OrderItemsTable.selectAll().where { OrderItemsTable.orderId eq uuidFrom(orderId) }.forEach { itemRow ->
            val productRow = ProductsTable.selectAll().where { ProductsTable.id eq itemRow[OrderItemsTable.productId] }.forUpdate().single()
            val restoredStock = productRow[ProductsTable.stock] + itemRow[OrderItemsTable.quantity]
            ProductsTable.update({ ProductsTable.id eq itemRow[OrderItemsTable.productId] }) {
                it[ProductsTable.stock] = restoredStock
            }
        }
    }

    /** Удаляет ключи идемпотентности старше заданного возраста; возвращает число удалённых. */
    suspend fun cleanupExpiredIdempotencyKeys(olderThanSeconds: Long): Int = withContext(Dispatchers.IO) {
        transaction {
            val cutoff = Instant.now().minusSeconds(olderThanSeconds)
            val expired = IdempotencyKeysTable.selectAll().where { IdempotencyKeysTable.createdAt less cutoff }.count()
            IdempotencyKeysTable.deleteWhere { IdempotencyKeysTable.createdAt less cutoff }
            expired.toInt()
        }
    }
}
