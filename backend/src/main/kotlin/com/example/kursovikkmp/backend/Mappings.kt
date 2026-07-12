package com.example.kursovikkmp.backend

import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.selectAll

// Преобразование строк Exposed (ResultRow) в доменные записи и DTO.
// Функции, делающие дополнительные запросы, должны вызываться внутри transaction { }.

/** Конвертирует строку БД в DTO категории. */
internal fun org.jetbrains.exposed.sql.ResultRow.toCategoryDto(): CategoryDto = CategoryDto(
    id = this[CategoriesTable.id].toString(),
    name = this[CategoriesTable.name],
    parentId = this[CategoriesTable.parentId]?.toString(),
    iconUrl = this[CategoriesTable.iconUrl],
    sortOrder = this[CategoriesTable.sortOrder],
)

/** Конвертирует строку БД в запись пользователя. */
internal fun org.jetbrains.exposed.sql.ResultRow.toUserRecord(): UserRecord = UserRecord(
    id = this[UsersTable.id].toString(),
    email = this[UsersTable.email],
    passwordHash = this[UsersTable.passwordHash],
    fullName = this[UsersTable.fullName],
    phone = this[UsersTable.phone],
    avatarUrl = this[UsersTable.avatarUrl],
    defaultAddressId = this[UsersTable.defaultAddressId]?.toString(),
    createdAt = this[UsersTable.createdAt],
    isAdmin = this[UsersTable.isAdmin],
)

/**
 * Пакетная конвертация строк товаров с групповой загрузкой изображений
 * и количества отзывов (без проблемы N+1).
 */
internal fun Iterable<org.jetbrains.exposed.sql.ResultRow>.toProductRecords(): List<ProductRecord> {
    val rows = toList()
    if (rows.isEmpty()) return emptyList()
    val productIds = rows.map { it[ProductsTable.id] }
    val imagesByProduct = ProductImagesTable.selectAll()
        .where { ProductImagesTable.productId inList productIds }
        .orderBy(ProductImagesTable.sortOrder to SortOrder.ASC)
        .groupBy { it[ProductImagesTable.productId] }
        .mapValues { (_, rows) -> rows.map { productImageUrl(it[ProductImagesTable.url]) } }
    val reviewCountsByProduct = ReviewsTable.selectAll()
        .where { ReviewsTable.productId inList productIds }
        .groupBy { it[ReviewsTable.productId] }
        .mapValues { (_, rows) -> rows.size }
    return rows.map { row ->
        val pid = row[ProductsTable.id]
        ProductRecord(
            id = pid.toString(),
            categoryId = row[ProductsTable.categoryId].toString(),
            name = row[ProductsTable.name],
            description = row[ProductsTable.description],
            price = row[ProductsTable.price],
            discountPrice = row[ProductsTable.discountPrice],
            stock = row[ProductsTable.stock],
            rating = row[ProductsTable.rating],
            imageUrls = imagesByProduct[pid] ?: emptyList(),
            isActive = row[ProductsTable.isActive],
            soldLast30Days = row[ProductsTable.soldLast30Days],
            createdAt = row[ProductsTable.createdAt],
            reviewsCount = reviewCountsByProduct[pid] ?: 0,
        )
    }
}

/** Конвертирует одну строку товара (изображения и отзывы загружаются отдельными запросами). */
internal fun org.jetbrains.exposed.sql.ResultRow.toProductRecord(): ProductRecord {
    val productId = this[ProductsTable.id]
    return ProductRecord(
        id = productId.toString(),
        categoryId = this[ProductsTable.categoryId].toString(),
        name = this[ProductsTable.name],
        description = this[ProductsTable.description],
        price = this[ProductsTable.price],
        discountPrice = this[ProductsTable.discountPrice],
        stock = this[ProductsTable.stock],
        rating = this[ProductsTable.rating],
        imageUrls = ProductImagesTable.selectAll().where { ProductImagesTable.productId eq productId }
            .sortedBy { it[ProductImagesTable.sortOrder] }
            .map { row -> productImageUrl(row[ProductImagesTable.url]) },
        isActive = this[ProductsTable.isActive],
        soldLast30Days = this[ProductsTable.soldLast30Days],
        createdAt = this[ProductsTable.createdAt],
        reviewsCount = ReviewsTable.selectAll().where { ReviewsTable.productId eq productId }.count().toInt(),
    )
}

/** Конвертирует строку в DTO товара. */
internal fun org.jetbrains.exposed.sql.ResultRow.toProductDto(): ProductDto = toProductRecord().toDto()

/** Конвертирует строку в запись PIN-кода устройства. */
internal fun org.jetbrains.exposed.sql.ResultRow.toPinRecord(): DevicePinRecord = DevicePinRecord(
    id = this[DevicePinsTable.id].toString(),
    userId = this[DevicePinsTable.userId].toString(),
    deviceId = this[DevicePinsTable.deviceId].toString(),
    deviceName = this[DevicePinsTable.deviceName],
    pinHash = this[DevicePinsTable.pinHash],
    failedAttempts = this[DevicePinsTable.failedAttempts],
    lockCount = this[DevicePinsTable.lockCount],
    lockedUntil = this[DevicePinsTable.lockedUntil],
    createdAt = this[DevicePinsTable.createdAt],
    lastUsedAt = this[DevicePinsTable.lastUsedAt],
)

/** Конвертирует строку в DTO адреса. */
internal fun org.jetbrains.exposed.sql.ResultRow.toAddressDto(): AddressDto = AddressDto(
    id = this[AddressesTable.id].toString(),
    userId = this[AddressesTable.userId].toString(),
    city = this[AddressesTable.city],
    street = this[AddressesTable.street],
    house = this[AddressesTable.house],
    apartment = this[AddressesTable.apartment],
    comment = this[AddressesTable.comment],
)

/** Конвертирует строку заказа с загрузкой позиций и платежа. */
internal fun org.jetbrains.exposed.sql.ResultRow.toOrderDto(): OrderDto {
    val orderId = this[OrdersTable.id]
    val items = OrderItemsTable.selectAll().where { OrderItemsTable.orderId eq orderId }.map { itemRow ->
        OrderItemDto(
            productId = itemRow[OrderItemsTable.productId].toString(),
            productName = itemRow[OrderItemsTable.productName],
            quantity = itemRow[OrderItemsTable.quantity],
            priceSnapshot = itemRow[OrderItemsTable.priceSnapshot],
        )
    }
    val paymentMethod = this[OrdersTable.paymentId]?.let { paymentId ->
        PaymentsTable.selectAll().where { PaymentsTable.id eq paymentId }
            .singleOrNull()
            ?.let { PaymentMethod.valueOf(it[PaymentsTable.method]) }
    }
    return OrderDto(
        id = orderId.toString(),
        number = this[OrdersTable.number],
        userId = this[OrdersTable.userId].toString(),
        status = OrderStatus.valueOf(this[OrdersTable.status]),
        items = items,
        totalAmount = this[OrdersTable.totalAmount],
        deliveryAddressId = this[OrdersTable.deliveryAddressId].toString(),
        deliveryAddress = this[OrdersTable.deliveryAddressSnapshot],
        paymentId = this[OrdersTable.paymentId]?.toString(),
        paymentMethod = paymentMethod,
        createdAt = this[OrdersTable.createdAt].toString(),
        comment = this[OrdersTable.comment],
    )
}

/** Пакетная конвертация заказов: позиции и способы оплаты загружаются групповыми запросами. */
internal fun List<org.jetbrains.exposed.sql.ResultRow>.toOrderDtos(): List<OrderDto> {
    if (isEmpty()) return emptyList()
    val orderIds = map { it[OrdersTable.id] }
    val itemsByOrder = OrderItemsTable.selectAll()
        .where { OrderItemsTable.orderId inList orderIds }
        .groupBy { it[OrderItemsTable.orderId] }
        .mapValues { (_, rows) ->
            rows.map { itemRow ->
                OrderItemDto(
                    productId = itemRow[OrderItemsTable.productId].toString(),
                    productName = itemRow[OrderItemsTable.productName],
                    quantity = itemRow[OrderItemsTable.quantity],
                    priceSnapshot = itemRow[OrderItemsTable.priceSnapshot],
                )
            }
        }
    val paymentIds = mapNotNull { it[OrdersTable.paymentId] }
    val paymentMethodsById = if (paymentIds.isNotEmpty()) {
        PaymentsTable.selectAll()
            .where { PaymentsTable.id inList paymentIds }
            .associate { it[PaymentsTable.id] to PaymentMethod.valueOf(it[PaymentsTable.method]) }
    } else {
        emptyMap()
    }
    return map { row ->
        val paymentMethod = row[OrdersTable.paymentId]?.let { paymentMethodsById[it] }
        OrderDto(
            id = row[OrdersTable.id].toString(),
            number = row[OrdersTable.number],
            userId = row[OrdersTable.userId].toString(),
            status = OrderStatus.valueOf(row[OrdersTable.status]),
            items = itemsByOrder[row[OrdersTable.id]] ?: emptyList(),
            totalAmount = row[OrdersTable.totalAmount],
            deliveryAddressId = row[OrdersTable.deliveryAddressId].toString(),
            deliveryAddress = row[OrdersTable.deliveryAddressSnapshot],
            paymentId = row[OrdersTable.paymentId]?.toString(),
            paymentMethod = paymentMethod,
            createdAt = row[OrdersTable.createdAt].toString(),
            comment = row[OrdersTable.comment],
        )
    }
}

/** Конвертирует строку платежа в DTO. */
internal fun org.jetbrains.exposed.sql.ResultRow.toPaymentDto(): PaymentDto = PaymentDto(
    id = this[PaymentsTable.id].toString(),
    orderId = this[PaymentsTable.orderId].toString(),
    method = PaymentMethod.valueOf(this[PaymentsTable.method]),
    status = PaymentStatus.valueOf(this[PaymentsTable.status]),
    amount = this[PaymentsTable.amount],
    transactionId = this[PaymentsTable.transactionId],
)

/** Разбор UUID из доверенного источника (БД); при ошибке бросает IllegalArgumentException. */
internal fun uuidFrom(id: String): java.util.UUID = java.util.UUID.fromString(id)

/** Разбор UUID из пользовательского ввода (с 400 при ошибке). */
internal fun parseUuid(id: String): java.util.UUID =
    runCatching { java.util.UUID.fromString(id) }.getOrElse {
        throw ApiException(io.ktor.http.HttpStatusCode.BadRequest, "INVALID_UUID", "Invalid UUID: $id")
    }

/** Формирует публичный URL изображения товара по имени файла. */
internal fun productImageUrl(fileName: String): String {
    return "/images/products/$fileName"
}
