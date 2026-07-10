package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import java.math.BigDecimal
import java.time.Instant
import kotlin.math.ceil
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.select
import org.jetbrains.exposed.sql.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.coalesce
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.transactions.transaction

// ShopStore — слой доступа к данным через Exposed (PostgreSQL).
// Методы выполняются в транзакциях, состояние хранится в БД (Flyway-миграции).
internal class ShopStore(
    private val keycloak: KeycloakAuthBackend? = KeycloakAuthBackend.fromEnvironment(),
    private val config: AppConfig = AppConfig.fromEnvironment(),
) {
    private val localAuthEnabled = config.authBackend == "local"
    private val sessions = TokenService()
    private val orderService = OrderService()
    private val paymentService = PaymentService(orderService)
    private val cartService = CartService()
    private val addressService = AddressService()
    private val reviewService = ReviewService()
    private val catalogService = CatalogService()
    private val searchService = SearchService(catalogService)
    private val userService = UserService(keycloak, config, sessions)

    suspend fun register(request: RegisterRequest): TokenResponse = withContext(Dispatchers.IO) {
        validateEmail(request.email)
        validatePhone(request.phone)
        validatePassword(request.password)
        requireConfiguredAuthBackend()
        val email = request.email.trim().lowercase()
        transaction {
            val existing = UsersTable.selectAll().where { UsersTable.email eq email }.singleOrNull()
            if (existing != null) {
                throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
            }
        }
        val kc = keycloak
        if (kc != null) {
            val clientUserId = uuid()
            val realUserId = kc.createKeycloakUser(request, clientUserId)
            try {
                transaction {
                    val adminFlag = AuthSupport.isAdminEmail(config, email) && !AuthSupport.anyAdminExistsInDb(config)
                    UsersTable.insert {
                        it[UsersTable.id] = uuidFrom(realUserId)
                        it[UsersTable.email] = email
                        it[UsersTable.passwordHash] = ""
                        it[UsersTable.fullName] = request.fullName.trim()
                        it[UsersTable.phone] = request.phone.trim()
                        it[UsersTable.avatarUrl] = null
                        it[UsersTable.defaultAddressId] = null
                        it[UsersTable.isAdmin] = adminFlag
                        it[UsersTable.createdAt] = nowInstant()
                    }
                }
            } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                val sqlState = (e.cause as? java.sql.SQLException)?.sqlState
                if (sqlState == "23505") {
                    runCatching {
                        transaction {
                            UsersTable.insert {
                                it[UsersTable.id] = uuidFrom(realUserId)
                                it[UsersTable.email] = email
                                it[UsersTable.passwordHash] = ""
                                it[UsersTable.fullName] = request.fullName.trim()
                                it[UsersTable.phone] = request.phone.trim()
                                it[UsersTable.avatarUrl] = null
                                it[UsersTable.defaultAddressId] = null
                                it[UsersTable.isAdmin] = false
                                it[UsersTable.createdAt] = nowInstant()
                            }
                        }
                    }.onFailure {
                        runCatching { kc.deleteKeycloakUser(realUserId) }
                            .onFailure { err -> System.err.println("WARN: Rollback failed to delete Keycloak user $realUserId: ${err.message}") }
                        throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
                    }
                } else {
                    runCatching { kc.deleteKeycloakUser(realUserId) }
                        .onFailure { err -> System.err.println("WARN: Rollback failed to delete Keycloak user $realUserId: ${err.message}") }
                    throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
                }
            } catch (e: Exception) {
                runCatching { kc.deleteKeycloakUser(realUserId) }
                    .onFailure { err -> System.err.println("WARN: Rollback failed to delete Keycloak user $realUserId: ${err.message}") }
                throw e
            }
            try {
                kc.login(LoginRequest(request.email, request.password), realUserId)
            } catch (e: Exception) {
                runCatching { kc.deleteKeycloakUser(realUserId) }
                    .onFailure { err -> System.err.println("WARN: Rollback failed to delete Keycloak user $realUserId: ${err.message}") }
                transaction {
                    UsersTable.deleteWhere { UsersTable.id eq uuidFrom(realUserId) }
                }
                throw e
            }
        } else {
            var userId: String? = null
            try {
                userId = transaction {
                    val newUserId = uuid()
                    val adminFlag = AuthSupport.isAdminEmail(config, email) && !AuthSupport.anyAdminExistsInDb(config)
                    UsersTable.insert {
                        it[UsersTable.id] = uuidFrom(newUserId)
                        it[UsersTable.email] = email
                        it[UsersTable.passwordHash] = Passwords.hash(request.password)
                        it[UsersTable.fullName] = request.fullName.trim()
                        it[UsersTable.phone] = request.phone.trim()
                        it[UsersTable.avatarUrl] = null
                        it[UsersTable.defaultAddressId] = null
                        it[UsersTable.isAdmin] = adminFlag
                        it[UsersTable.createdAt] = nowInstant()
                    }
                    newUserId
                }
            } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                val sqlState = (e.cause as? java.sql.SQLException)?.sqlState
                if (sqlState == "23505") {
                    userId = runCatching {
                        transaction {
                            val newUserId = uuid()
                            UsersTable.insert {
                                it[UsersTable.id] = uuidFrom(newUserId)
                                it[UsersTable.email] = email
                                it[UsersTable.passwordHash] = Passwords.hash(request.password)
                                it[UsersTable.fullName] = request.fullName.trim()
                                it[UsersTable.phone] = request.phone.trim()
                                it[UsersTable.avatarUrl] = null
                                it[UsersTable.defaultAddressId] = null
                                it[UsersTable.isAdmin] = false
                                it[UsersTable.createdAt] = nowInstant()
                            }
                            newUserId
                        }
                    }.getOrElse {
                        throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
                    }
                } else {
                    throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
                }
            }
            sessions.issue(userId!!).toResponse(userId!!)
        }
    }

    suspend fun login(request: LoginRequest): TokenResponse = withContext(Dispatchers.IO) {
        keycloak?.let {
            return@withContext it.login(request, uuid())
        }
        requireConfiguredAuthBackend()
        val user = transaction {
            UsersTable.selectAll().where { UsersTable.email eq request.email.trim().lowercase() }
                .singleOrNull()?.toUserRecord()
                ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        if (!Passwords.verify(request.password, user.passwordHash)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        sessions.issue(user.id).toResponse(user.id)
    }

    suspend fun refresh(request: RefreshRequest): TokenResponse = withContext(Dispatchers.IO) {
        keycloak?.let { return@withContext it.refresh(request.refreshToken) }
        requireConfiguredAuthBackend()
        val userId = sessions.refresh(request.refreshToken)
        sessions.issue(userId).toResponse(userId)
    }

    suspend fun logout(userId: String, refreshToken: String?) = withContext(Dispatchers.IO) {
        val kc = keycloak
        if (kc != null) {
            if (refreshToken != null) {
                kc.logout(refreshToken)
            } else {
                kc.logoutAllSessions(userId)
            }
        } else {
            sessions.logout(userId, refreshToken)
        }
    }

    suspend fun userByAccessToken(accessToken: String): UserRecord = userService.userByAccessToken(accessToken)

    suspend fun userById(userId: String): UserRecord = userService.userById(userId)

    suspend fun userDto(userId: String): UserDto = userService.userDto(userId)

    suspend fun sessionResponse(userId: String, deviceId: String?): SessionResponse = userService.sessionResponse(userId, deviceId)

    suspend fun updateProfile(userId: String, request: UpdateProfileRequest): UserDto = userService.updateProfile(userId, request)

    suspend fun updateAvatar(userId: String, avatarUrl: String): UserDto = userService.updateAvatar(userId, avatarUrl)

    suspend fun changePassword(userId: String, request: ChangePasswordRequest) = userService.changePassword(userId, request)

    suspend fun createPin(userId: String, request: PinSetRequest) = userService.createPin(userId, request)

    suspend fun loginByPin(request: PinLoginRequest): TokenResponse = userService.loginByPin(request)

    suspend fun changePin(userId: String, request: PinChangeRequest) = userService.changePin(userId, request)

    suspend fun deletePin(userId: String, deviceId: String) = userService.deletePin(userId, deviceId)

    suspend fun getPinDevices(userId: String): List<DevicePinDto> = userService.getPinDevices(userId)

    suspend fun getCategories(parentId: String?): List<CategoryDto> = catalogService.getCategories(parentId)

    suspend fun getCategory(id: String): CategoryDto = catalogService.getCategory(id)

    suspend fun getProduct(id: String): ProductDto = catalogService.getProduct(id)

    suspend fun listProducts(categoryId: String?, page: Int, size: Int, sort: String?): PageResponse<ProductSummaryDto> =
        catalogService.listProducts(categoryId, page, size, sort)

    suspend fun popularProducts(limit: Int): List<ProductSummaryDto> = searchService.popularProducts(limit)

    suspend fun patchStock(productId: String, delta: Int): ProductDto = catalogService.patchStock(productId, delta)

    suspend fun searchProducts(
        q: String,
        categoryId: String?,
        priceMin: BigDecimal?,
        priceMax: BigDecimal?,
        page: Int,
        size: Int,
    ): PageResponse<ProductSummaryDto> = searchService.searchProducts(q, categoryId, priceMin, priceMax, page, size)
    suspend fun getCart(userId: String): CartDto = cartService.getCart(userId)

    suspend fun addCartItem(userId: String, request: AddCartItemRequest, idempotencyKey: String? = null): CartDto =
        cartService.addCartItem(userId, request, idempotencyKey)

    suspend fun updateCartItem(userId: String, productId: String, request: UpdateCartItemRequest): CartDto =
        cartService.updateCartItem(userId, productId, request)

    suspend fun removeCartItem(userId: String, productId: String): CartDto =
        cartService.removeCartItem(userId, productId)

    suspend fun clearCart(userId: String) = cartService.clearCart(userId)

    suspend fun createOrder(userId: String, request: CreateOrderRequest, idempotencyKey: String? = null): OrderDto =
        orderService.createOrder(userId, request, idempotencyKey)

    suspend fun listOrders(userId: String, page: Int, size: Int, status: String?): PageResponse<OrderDto> =
        orderService.listOrders(userId, page, size, status)

    suspend fun getOrder(userId: String, orderId: String): OrderDto =
        orderService.getOrder(userId, orderId)

    suspend fun cancelOrder(userId: String, orderId: String): OrderDto =
        orderService.cancelOrder(userId, orderId)

    suspend fun transitionOrderStatus(orderId: String, newStatus: OrderStatus): OrderDto =
        orderService.transitionOrderStatus(orderId, newStatus)

    suspend fun cancelExpiredOrders(pendingOlderThanMinutes: Int, authorizedOlderThanMinutes: Int): Int =
        orderService.cancelExpiredOrders(pendingOlderThanMinutes, authorizedOlderThanMinutes)

    suspend fun getAddresses(userId: String): List<AddressDto> = addressService.getAddresses(userId)

    suspend fun createAddress(userId: String, request: UpsertAddressRequest): AddressDto = addressService.createAddress(userId, request)

    suspend fun updateAddress(userId: String, addressId: String, request: UpsertAddressRequest): AddressDto = addressService.updateAddress(userId, addressId, request)

    suspend fun deleteAddress(userId: String, addressId: String) = addressService.deleteAddress(userId, addressId)

    suspend fun getPayment(userId: String, paymentId: String): PaymentDto =
        paymentService.getPayment(userId, paymentId)

    suspend fun confirmPayment(userId: String, paymentId: String): PaymentConfirmResponse =
        paymentService.confirmPayment(userId, paymentId)

    suspend fun paymentWebhookAtomic(request: PaymentWebhookRequest, webhookId: String): Boolean =
        paymentService.paymentWebhookAtomic(request, webhookId)

    suspend fun refundPayment(paymentId: String): PaymentDto =
        paymentService.refundPayment(paymentId)

    suspend fun cleanupExpiredWebhooks(olderThanSeconds: Long): Int =
        paymentService.cleanupExpiredWebhooks(olderThanSeconds)

    suspend fun cleanupExpiredIdempotencyKeys(olderThanSeconds: Long): Int = withContext(Dispatchers.IO) {
        transaction {
            val cutoff = Instant.now().minusSeconds(olderThanSeconds)
            val expired = IdempotencyKeysTable.selectAll().where { IdempotencyKeysTable.createdAt less cutoff }.count()
            IdempotencyKeysTable.deleteWhere { IdempotencyKeysTable.createdAt less cutoff }
            expired.toInt()
        }
    }

    suspend fun getReviews(productId: String, page: Int, size: Int): PageResponse<ReviewDto> =
        reviewService.getReviews(productId, page, size)

    suspend fun createReview(userId: String, productId: String, request: CreateReviewRequest): ReviewDto =
        reviewService.createReview(userId, productId, request)

    suspend fun deleteReview(user: UserRecord, reviewId: String) = reviewService.deleteReview(user, reviewId)

    private fun requireConfiguredAuthBackend() {
        AuthSupport.requireConfiguredAuthBackend(keycloak, localAuthEnabled)
    }
}

// Extension functions to convert ResultRow to records/DTOs

internal fun org.jetbrains.exposed.sql.ResultRow.toCategoryDto(): CategoryDto = CategoryDto(
    id = this[CategoriesTable.id].toString(),
    name = this[CategoriesTable.name],
    parentId = this[CategoriesTable.parentId]?.toString(),
    iconUrl = this[CategoriesTable.iconUrl],
    sortOrder = this[CategoriesTable.sortOrder],
)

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

internal fun org.jetbrains.exposed.sql.ResultRow.toProductDto(): ProductDto = toProductRecord().toDto()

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

internal fun org.jetbrains.exposed.sql.ResultRow.toAddressDto(): AddressDto = AddressDto(
    id = this[AddressesTable.id].toString(),
    userId = this[AddressesTable.userId].toString(),
    city = this[AddressesTable.city],
    street = this[AddressesTable.street],
    house = this[AddressesTable.house],
    apartment = this[AddressesTable.apartment],
    comment = this[AddressesTable.comment],
)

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
    return OrderDto(
        id = orderId.toString(),
        number = this[OrdersTable.number],
        userId = this[OrdersTable.userId].toString(),
        status = OrderStatus.valueOf(this[OrdersTable.status]),
        items = items,
        totalAmount = this[OrdersTable.totalAmount],
        deliveryAddressId = this[OrdersTable.deliveryAddressId].toString(),
        paymentId = this[OrdersTable.paymentId]?.toString(),
        createdAt = this[OrdersTable.createdAt].toString(),
        comment = this[OrdersTable.comment],
    )
}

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
    return map { row ->
        OrderDto(
            id = row[OrdersTable.id].toString(),
            number = row[OrdersTable.number],
            userId = row[OrdersTable.userId].toString(),
            status = OrderStatus.valueOf(row[OrdersTable.status]),
            items = itemsByOrder[row[OrdersTable.id]] ?: emptyList(),
            totalAmount = row[OrdersTable.totalAmount],
            deliveryAddressId = row[OrdersTable.deliveryAddressId].toString(),
            paymentId = row[OrdersTable.paymentId]?.toString(),
            createdAt = row[OrdersTable.createdAt].toString(),
            comment = row[OrdersTable.comment],
        )
    }
}

internal fun org.jetbrains.exposed.sql.ResultRow.toPaymentDto(): PaymentDto = PaymentDto(
    id = this[PaymentsTable.id].toString(),
    orderId = this[PaymentsTable.orderId].toString(),
    method = PaymentMethod.valueOf(this[PaymentsTable.method]),
    status = PaymentStatus.valueOf(this[PaymentsTable.status]),
    amount = this[PaymentsTable.amount],
    transactionId = this[PaymentsTable.transactionId],
)

// UUID helpers
internal fun uuidFrom(id: String): java.util.UUID = java.util.UUID.fromString(id)

internal fun parseUuid(id: String): java.util.UUID =
    runCatching { java.util.UUID.fromString(id) }.getOrElse {
        throw ApiException(HttpStatusCode.BadRequest, "INVALID_UUID", "Invalid UUID: $id")
    }

internal fun validateEmail(email: String) {
    val regex = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    if (!regex.matches(email.trim())) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Invalid email")
    }
}

internal val e164Regex = Regex("^\\+[1-9]\\d{7,14}$")

internal fun validatePhone(phone: String) {
    if (!e164Regex.matches(phone.trim())) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Phone must be in E.164 format")
    }
}

internal val trivialPasswords = setOf(
    "password", "12345678", "qwerty12", "admin123", "letmein1", "welcome1",
    "monkey12", "dragon12", "master12", "access12", "shadow12", "11111111",
    "sunshine", "princess", "football", "iloveyou", "trustno1", "123456789",
)

internal fun validatePassword(password: String) {
    if (password.length < 8) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password must contain at least 8 characters")
    }
    if (password.length > 128) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password must not exceed 128 characters")
    }
    if (!password.any { it.isLetter() } || !password.any { it.isDigit() }) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password must contain both letters and digits")
    }
    if (password.lowercase() in trivialPasswords) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password is too common, please choose a stronger one")
    }
}

internal val trivialPins = setOf(
    "1234", "2345", "3456", "4567", "5678", "6789",
    "4321", "5432", "6543", "7654", "8765", "9876",
    "0123", "3210", "123456", "654321", "012345", "543210",
)

internal fun validatePin(pin: String) {
    if (pin.length !in 4..6 || !pin.all { it.isDigit() }) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must contain 4-6 digits")
    }
    if (pin.toSet().size <= 1) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be all the same digit")
    }
    if (pin in trivialPins) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must contain 4-6 non-trivial digits")
    }
    if (isRepeatingTwoDigitPattern(pin)) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be a repeated two-digit pattern")
    }
    if (isRepeatingBlock(pin)) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be a repeated block pattern")
    }
    if (isPairedDigitPattern(pin)) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be composed of paired repeated digits")
    }
    if (isLowEntropySequence(pin)) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be a simple ascending or descending sequence")
    }
}

private fun isRepeatingTwoDigitPattern(pin: String): Boolean {
    if (pin.length % 2 != 0) return false
    return pin.chunked(2).distinct().size == 1
}

private fun isPairedDigitPattern(pin: String): Boolean {
    if (pin.length % 2 != 0) return false
    return pin.chunked(2).all { it.length == 2 && it[0] == it[1] }
}

private fun isRepeatingBlock(pin: String): Boolean {
    for (blockSize in 2..(pin.length / 2)) {
        if (pin.length % blockSize != 0) continue
        val block = pin.take(blockSize)
        if (pin == block.repeat(pin.length / blockSize)) {
            return true
        }
    }
    return false
}

private fun isLowEntropySequence(pin: String): Boolean {
    return pin.isAscendingSequence() || pin.isDescendingSequence()
}

private fun String.isAscendingSequence(): Boolean {
    for (i in 1 until length) {
        val prev = this[i - 1].digitToInt()
        val curr = this[i].digitToInt()
        if (curr != (prev + 1) % 10) return false
    }
    return true
}

private fun String.isDescendingSequence(): Boolean {
    for (i in 1 until length) {
        val prev = this[i - 1].digitToInt()
        val curr = this[i].digitToInt()
        if (curr != (prev + 9) % 10) return false
    }
    return true
}

internal fun productImageUrl(fileName: String): String {
    return "/images/products/$fileName"
}

internal val avatarUrlRegex = Regex("^/uploads/[A-Za-z0-9._/\\-]+$")

internal fun validateAddress(request: UpsertAddressRequest) {
    val city = request.city.trim()
    val street = request.street.trim()
    val house = request.house.trim()
    val apartment = request.apartment.trim()
    if (city.isEmpty() || city.length > 255)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "City must be 1-255 characters")
    if (street.isEmpty() || street.length > 255)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Street must be 1-255 characters")
    if (house.isEmpty() || house.length > 64)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "House must be 1-64 characters")
    if (apartment.length > 64)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Apartment must not exceed 64 characters")
}

internal fun validateAvatarUrl(url: String, userId: String? = null) {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.length > 512)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "avatarUrl is required and must not exceed 512 characters")
    if (!avatarUrlRegex.matches(trimmed) || trimmed.contains("..") || trimmed.contains("\\"))
        throw ApiException(HttpStatusCode.BadRequest, "INVALID_AVATAR_URL", "avatarUrl must be a relative /uploads/... path")
    if (userId != null && !trimmed.startsWith("/uploads/users/$userId/"))
        throw ApiException(HttpStatusCode.BadRequest, "INVALID_AVATAR_URL", "avatarUrl must be under /uploads/users/{yourUserId}/")
}


