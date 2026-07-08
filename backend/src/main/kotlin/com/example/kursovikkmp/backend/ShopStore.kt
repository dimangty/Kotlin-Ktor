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
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.*

// ShopStore — слой доступа к данным через Exposed (PostgreSQL).
// Методы выполняются в транзакциях, состояние хранится в БД (Flyway-миграции).
internal class ShopStore {
    private val keycloak = KeycloakAuthBackend.fromEnvironment()
    private val localAuthEnabled = authBackendMode() == "local"
    private val sessions = TokenService()

    fun register(request: RegisterRequest): TokenResponse = locked {
        validateEmail(request.email)
        validatePhone(request.phone)
        validatePassword(request.password)
        requireConfiguredAuthBackend()
        val email = request.email.trim().lowercase()
        val userId = transaction {
            val existing = UsersTable.selectAll().where { UsersTable.email eq email }.singleOrNull()
            if (existing != null) {
                throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
            }
            val newUserId = uuid()
            UsersTable.insert {
                it[UsersTable.id] = uuidFrom(newUserId)
                it[UsersTable.email] = email
                it[UsersTable.passwordHash] = if (keycloak != null) "" else Passwords.hash(request.password)
                it[UsersTable.fullName] = request.fullName.trim()
                it[UsersTable.phone] = request.phone.trim()
                it[UsersTable.avatarUrl] = null
                it[UsersTable.defaultAddressId] = null
                it[UsersTable.isAdmin] = isAdminEmail(email)
                it[UsersTable.createdAt] = now()
            }
            newUserId
        }
        keycloak?.registerAndLogin(request, userId) ?: sessions.issue(userId).toResponse(userId)
    }

    fun login(request: LoginRequest): TokenResponse = locked {
        val user = transaction {
            val row = UsersTable.selectAll().where { UsersTable.email eq request.email.trim().lowercase() }.singleOrNull()
            row?.toUserRecord() ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        keycloak?.let { return@locked it.login(request, user.id) }
        requireConfiguredAuthBackend()
        if (!Passwords.verify(request.password, user.passwordHash)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        sessions.issue(user.id).toResponse(user.id)
    }

    fun refresh(request: RefreshRequest): TokenResponse = locked {
        keycloak?.let { return@locked it.refresh(request.refreshToken) }
        requireConfiguredAuthBackend()
        val userId = sessions.refresh(request.refreshToken)
        sessions.issue(userId).toResponse(userId)
    }

    fun logout(userId: String, refreshToken: String?) = locked {
        if (keycloak != null && refreshToken != null) {
            keycloak.logout(refreshToken)
        } else {
            sessions.logout(userId, refreshToken)
        }
    }

    fun userByAccessToken(accessToken: String): UserRecord = locked {
        keycloak?.principal(accessToken)?.let { principal ->
            transaction {
                val existing = UsersTable.selectAll().where { UsersTable.id eq uuidFrom(principal.userId) }.singleOrNull()
                if (existing != null) {
                    val isAdminFromToken = principal.roles.contains("admin") || isAdminEmail(existing[UsersTable.email])
                    if (existing[UsersTable.isAdmin] != isAdminFromToken) {
                        UsersTable.update({ UsersTable.id eq uuidFrom(principal.userId) }) {
                            it[UsersTable.isAdmin] = isAdminFromToken
                        }
                    }
                    existing.toUserRecord()
                } else {
                    val email = principal.email?.trim()?.lowercase()
                        ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token email is missing")
                    val isAdmin = principal.roles.contains("admin") || isAdminEmail(email)
                    val user = UserRecord(
                        id = principal.userId,
                        email = email,
                        passwordHash = "",
                        fullName = principal.fullName.trim(),
                        phone = "",
                        avatarUrl = null,
                        defaultAddressId = null,
                        createdAt = now(),
                        isAdmin = isAdmin,
                    )
                    UsersTable.insert {
                        it[UsersTable.id] = uuidFrom(user.id)
                        it[UsersTable.email] = user.email
                        it[UsersTable.passwordHash] = user.passwordHash
                        it[UsersTable.fullName] = user.fullName
                        it[UsersTable.phone] = user.phone
                        it[UsersTable.avatarUrl] = user.avatarUrl
                        it[UsersTable.defaultAddressId] = null
                        it[UsersTable.isAdmin] = user.isAdmin
                        it[UsersTable.createdAt] = user.createdAt
                    }
                    user
                }
            }
        } ?: run {
            requireConfiguredAuthBackend()
            val userId = sessions.userId(accessToken)
            transaction {
                UsersTable.selectAll().where { UsersTable.id eq uuidFrom(userId) }.singleOrNull()?.toUserRecord()
                    ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid token")
            }
        }
    }

    fun userDto(userId: String): UserDto = locked {
        transaction { requireUser(userId).toDto() }
    }

    fun sessionResponse(userId: String, deviceId: String?): SessionResponse = locked {
        transaction {
            val user = requireUser(userId).toDto()
            val pinEnabled = deviceId?.let { did ->
                runCatching { parseUuid(did) }.getOrNull()?.let { uuid ->
                    DevicePinsTable.selectAll().where {
                        (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq uuid)
                    }.singleOrNull() != null
                } ?: false
            } ?: false
            val cartItemsCount = CartItemsTable.selectAll().where {
                CartItemsTable.userId eq uuidFrom(userId)
            }.sumOf { it[CartItemsTable.quantity] }
            SessionResponse(user = user, device = DeviceSessionDto(pinEnabled), cartItemsCount = cartItemsCount)
        }
    }

    fun updateProfile(userId: String, request: UpdateProfileRequest): UserDto = locked {
        if (request.email != null) {
            throw ApiException(HttpStatusCode.BadRequest, "EMAIL_CHANGE_NOT_ALLOWED", "Email cannot be changed here")
        }
        transaction {
            val current = requireUser(userId)
            request.defaultAddressId?.let { addressId ->
                val address = AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.singleOrNull()
                    ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
                if (address[AddressesTable.userId].toString() != userId) {
                    throw ApiException(HttpStatusCode.Forbidden, "ADDRESS_FORBIDDEN", "Address belongs to another user")
                }
            }
            UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                it[UsersTable.fullName] = request.fullName.trim()
                it[UsersTable.phone] = request.phone.trim()
                it[UsersTable.defaultAddressId] = request.defaultAddressId?.let(::uuidFrom)
            }
            requireUser(userId).toDto()
        }
    }

    fun updateAvatar(userId: String, avatarUrl: String): UserDto = locked {
        transaction {
            UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                it[UsersTable.avatarUrl] = avatarUrl.trim()
            }
            requireUser(userId).toDto()
        }
    }

    fun changePassword(userId: String, request: ChangePasswordRequest) = locked {
        validatePassword(request.newPassword)
        val user = transaction { requireUser(userId) }
        if (keycloak != null) {
            // В Keycloak-режиме пароль живёт в Keycloak — меняем через Admin REST API.
            keycloak.login(LoginRequest(user.email, request.oldPassword), user.id)
            keycloak.changePassword(userId, request.newPassword)
            // Keycloak-режим: TODO — отозвать сессии через POST /admin/realms/{realm}/users/{id}/logout (manual verification)
            return@locked
        }
        requireConfiguredAuthBackend()
        if (!Passwords.verify(request.oldPassword, user.passwordHash)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        transaction {
            UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                it[UsersTable.passwordHash] = Passwords.hash(request.newPassword)
            }
        }
        sessions.logout(userId, null)
    }

    fun createPin(userId: String, request: PinSetRequest) = locked {
        validatePin(request.pin)
        val deviceId = parseUuid(request.deviceId)
        transaction {
            val existing = DevicePinsTable.selectAll().where {
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq deviceId)
            }.singleOrNull()
            if (existing != null) {
                throw ApiException(HttpStatusCode.Conflict, "PIN_ALREADY_SET", "PIN already set")
            }
            DevicePinsTable.insert {
                it[DevicePinsTable.id] = uuidFrom(uuid())
                it[DevicePinsTable.userId] = uuidFrom(userId)
                it[DevicePinsTable.deviceId] = deviceId
                it[DevicePinsTable.deviceName] = request.deviceName
                it[DevicePinsTable.pinHash] = PinHashes.hash(request.pin)
                it[DevicePinsTable.failedAttempts] = 0
                it[DevicePinsTable.lockCount] = 0
                it[DevicePinsTable.lockedUntil] = null
                it[DevicePinsTable.createdAt] = now()
                it[DevicePinsTable.lastUsedAt] = now()
            }
        }
    }

    fun loginByPin(request: PinLoginRequest): TokenResponse = locked {
        val deviceId = parseUuid(request.deviceId)
        val record = transaction {
            // Уникальный индекс — (userId, deviceId); deviceId генерируется клиентом как UUID v4.
            // Теоретически возможен коллизия deviceId между пользователями; в этом случае
            // firstOrNull() возвращает первую запись (практически нереализуемый сценарий).
            val row = DevicePinsTable.selectAll().where { DevicePinsTable.deviceId eq deviceId }.firstOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PIN_NOT_SET", "PIN is not set")
            row.toPinRecord()
        }
        record.lockedUntil?.let { lockedUntil ->
            if (Instant.parse(lockedUntil).isAfter(Instant.now())) {
                throw ApiException(
                    HttpStatusCode(423, "Locked"),
                    "PIN_LOCKED",
                    "PIN is locked",
                    mapOf("lockedUntil" to lockedUntil),
                )
            }
        }
        if (!PinHashes.verify(request.pin, record.pinHash)) {
            val failedAttempts = record.failedAttempts + 1
            val attemptsLeft = 5 - failedAttempts
            if (failedAttempts >= 5) {
                val lockCount = record.lockCount + 1
                if (lockCount >= 3) {
                    transaction {
                        DevicePinsTable.deleteWhere { DevicePinsTable.id eq uuidFrom(record.id) }
                    }
                    throw ApiException(HttpStatusCode.NotFound, "PIN_NOT_SET", "PIN has been removed")
                }
                val lockedUntil = Instant.now().plusSeconds(300).toString()
                transaction {
                    DevicePinsTable.update({ DevicePinsTable.id eq uuidFrom(record.id) }) {
                        it[DevicePinsTable.failedAttempts] = 0
                        it[DevicePinsTable.lockCount] = lockCount
                        it[DevicePinsTable.lockedUntil] = lockedUntil
                    }
                }
                throw ApiException(
                    HttpStatusCode(423, "Locked"),
                    "PIN_LOCKED",
                    "PIN is locked",
                    mapOf("lockedUntil" to lockedUntil),
                )
            }
            transaction {
                DevicePinsTable.update({ DevicePinsTable.id eq uuidFrom(record.id) }) {
                    it[DevicePinsTable.failedAttempts] = failedAttempts
                }
            }
            throw ApiException(
                HttpStatusCode.Unauthorized,
                "INVALID_PIN",
                "Invalid PIN",
                mapOf("attemptsLeft" to attemptsLeft.toString()),
            )
        }
        transaction {
            DevicePinsTable.update({ DevicePinsTable.id eq uuidFrom(record.id) }) {
                it[DevicePinsTable.failedAttempts] = 0
                it[DevicePinsTable.lockCount] = 0
                it[DevicePinsTable.lockedUntil] = null
                it[DevicePinsTable.lastUsedAt] = now()
            }
        }
        keycloak?.tokenExchange(record.userId) ?: sessions.issue(record.userId).toResponse(record.userId)
    }

    fun changePin(userId: String, request: PinChangeRequest) = locked {
        validatePin(request.newPin)
        val deviceId = parseUuid(request.deviceId)
        transaction {
            val row = DevicePinsTable.selectAll().where {
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq deviceId)
            }.singleOrNull() ?: throw ApiException(HttpStatusCode.NotFound, "PIN_NOT_SET", "PIN is not set")
            if (!PinHashes.verify(request.currentPin, row[DevicePinsTable.pinHash])) {
                throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "Invalid PIN")
            }
            DevicePinsTable.update({
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq deviceId)
            }) {
                it[DevicePinsTable.pinHash] = PinHashes.hash(request.newPin)
                it[DevicePinsTable.failedAttempts] = 0
                it[DevicePinsTable.lockedUntil] = null
            }
        }
    }

    fun deletePin(userId: String, deviceId: String) = locked {
        val devId = parseUuid(deviceId)
        transaction {
            val deleted = DevicePinsTable.deleteWhere {
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq devId)
            }
            if (deleted == 0) throw ApiException(HttpStatusCode.NotFound, "PIN_NOT_SET", "PIN is not set")
        }
    }

    fun getPinDevices(userId: String): List<DevicePinDto> = locked {
        transaction {
            DevicePinsTable.selectAll().where { DevicePinsTable.userId eq uuidFrom(userId) }.map { row ->
                DevicePinDto(
                    deviceId = row[DevicePinsTable.deviceId].toString(),
                    deviceName = row[DevicePinsTable.deviceName],
                    createdAt = row[DevicePinsTable.createdAt],
                    lastUsedAt = row[DevicePinsTable.lastUsedAt],
                    lockedUntil = row[DevicePinsTable.lockedUntil],
                )
            }
        }
    }

    fun getCategories(parentId: String?): List<CategoryDto> = locked {
        transaction {
            CategoriesTable.selectAll().where {
                if (parentId == null) CategoriesTable.parentId.isNull()
                else CategoriesTable.parentId eq uuidFrom(parentId)
            }.orderBy(CategoriesTable.sortOrder).map { it.toCategoryDto() }
        }
    }

    fun getCategory(id: String): CategoryDto = locked {
        transaction {
            CategoriesTable.selectAll().where { CategoriesTable.id eq uuidFrom(id) }.singleOrNull()?.toCategoryDto()
                ?: throw ApiException(HttpStatusCode.NotFound, "CATEGORY_NOT_FOUND", "Category not found")
        }
    }

    fun getProduct(id: String): ProductDto = locked {
        transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(id) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            if (!row[ProductsTable.isActive]) {
                throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            }
            row.toProductDto()
        }
    }

    fun listProducts(categoryId: String?, page: Int, size: Int, sort: String?): PageResponse<ProductSummaryDto> = locked {
        transaction {
            val categoryFilter = categoryId?.let(::categoryWithDescendants)
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            var query = ProductsTable.selectAll().where { ProductsTable.isActive eq true }
            val allItems = query.map { it.toProductRecord() }
                .let { if (categoryFilter != null) it.filter { r -> r.categoryId in categoryFilter } else it }
            val sorted = when (sort) {
                "price_asc" -> allItems.sortedBy { it.salePrice() }
                "price_desc" -> allItems.sortedByDescending { it.salePrice() }
                "rating" -> allItems.sortedByDescending { it.rating }
                "new" -> allItems.sortedWith(compareByDescending<ProductRecord> { it.createdAt }.thenBy { it.name })
                else -> allItems.sortedBy { it.name }
            }
            val totalItems = sorted.size.toLong()
            val from = (safePage * safeSize).coerceAtMost(sorted.size)
            val to = (from + safeSize).coerceAtMost(sorted.size)
            val items = sorted.subList(from, to).map { it.toSummaryDto() }
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    fun searchProducts(
        q: String,
        categoryId: String?,
        priceMin: BigDecimal?,
        priceMax: BigDecimal?,
        page: Int,
        size: Int,
    ): PageResponse<ProductSummaryDto> = locked {
        val normalized = q.trim().lowercase()
        transaction {
            val categoryFilter = categoryId?.let(::categoryWithDescendants)
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            var query = ProductsTable.selectAll().where { ProductsTable.isActive eq true }
            if (normalized.isNotBlank()) {
                query = query.andWhere {
                    (ProductsTable.name.lowerCase() like "%$normalized%") or
                        (ProductsTable.description.lowerCase() like "%$normalized%")
                }
            }
            if (priceMin != null) {
                query = query.andWhere { ProductsTable.price greaterEq priceMin }
            }
            if (priceMax != null) {
                query = query.andWhere { ProductsTable.price lessEq priceMax }
            }
            val allItems = query.map { it.toProductRecord() }
                .let { if (categoryFilter != null) it.filter { r -> r.categoryId in categoryFilter } else it }
                .sortedByDescending { it.rating }
            val totalItems = allItems.size.toLong()
            val from = (safePage * safeSize).coerceAtMost(allItems.size)
            val to = (from + safeSize).coerceAtMost(allItems.size)
            val items = allItems.subList(from, to).map { it.toSummaryDto() }
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    fun popularProducts(limit: Int): List<ProductSummaryDto> = locked {
        transaction {
            ProductsTable.selectAll().where { ProductsTable.isActive eq true }
                .sortedByDescending { it[ProductsTable.soldLast30Days] }
                .take(limit.coerceIn(1, 50))
                .map { it.toProductRecord().toSummaryDto() }
        }
    }

    fun patchStock(productId: String, delta: Int): ProductDto = locked {
        transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            val nextStock = row[ProductsTable.stock] + delta
            if (nextStock < 0) {
                throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "Stock cannot be negative")
            }
            ProductsTable.update({ ProductsTable.id eq uuidFrom(productId) }) {
                it[ProductsTable.stock] = nextStock
            }
            ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.single().toProductDto()
        }
    }

    fun getCart(userId: String): CartDto = locked { buildCart(userId) }

    fun addCartItem(userId: String, request: AddCartItemRequest): CartDto = locked {
        if (request.quantity <= 0) {
            throw ApiException(HttpStatusCode.BadRequest, "INVALID_QUANTITY", "Quantity must be positive")
        }
        val product = activeProduct(request.productId)
        transaction {
            val existing = CartItemsTable.selectAll().where {
                (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(request.productId))
            }.singleOrNull()
            val nextQuantity = (existing?.get(CartItemsTable.quantity) ?: 0) + request.quantity
            if (nextQuantity > product.stock) {
                throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "Requested quantity exceeds stock")
            }
            if (existing != null) {
                CartItemsTable.update({
                    (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(request.productId))
                }) {
                    it[CartItemsTable.quantity] = nextQuantity
                }
            } else {
                CartItemsTable.insert {
                    it[CartItemsTable.userId] = uuidFrom(userId)
                    it[CartItemsTable.productId] = uuidFrom(request.productId)
                    it[CartItemsTable.quantity] = nextQuantity
                }
            }
        }
        buildCart(userId)
    }

    fun updateCartItem(userId: String, productId: String, request: UpdateCartItemRequest): CartDto = locked {
        val product = activeProduct(productId)
        transaction {
            if (request.quantity <= 0) {
                CartItemsTable.deleteWhere {
                    (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(productId))
                }
            } else {
                if (request.quantity > product.stock) {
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
                    }
                } else {
                    CartItemsTable.insert {
                        it[CartItemsTable.userId] = uuidFrom(userId)
                        it[CartItemsTable.productId] = uuidFrom(productId)
                        it[CartItemsTable.quantity] = request.quantity
                    }
                }
            }
        }
        buildCart(userId)
    }

    fun removeCartItem(userId: String, productId: String): CartDto = locked {
        transaction {
            CartItemsTable.deleteWhere {
                (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(productId))
            }
        }
        buildCart(userId)
    }

    fun clearCart(userId: String) = locked {
        transaction {
            CartItemsTable.deleteWhere { CartItemsTable.userId eq uuidFrom(userId) }
        }
    }

    fun createOrder(userId: String, request: CreateOrderRequest): OrderDto = locked {
        transaction {
            val cartItems = CartItemsTable.selectAll().where { CartItemsTable.userId eq uuidFrom(userId) }.toList()
            if (cartItems.isEmpty()) {
                throw ApiException(HttpStatusCode.BadRequest, "CART_IS_EMPTY", "Cart is empty")
            }
            val address = AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(request.deliveryAddressId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
            if (address[AddressesTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "ADDRESS_FORBIDDEN", "Address belongs to another user")
            }

            val orderItems = cartItems.map { row ->
                val productId = row[CartItemsTable.productId].toString()
                val product = activeProduct(productId)
                OrderItemDto(productId, product.name, row[CartItemsTable.quantity], product.salePrice())
            }
            orderItems.forEach { item ->
                val productRow = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(item.productId) }.singleOrNull()
                    ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
                if (productRow[ProductsTable.stock] < item.quantity) {
                    throw ApiException(
                        HttpStatusCode.Conflict,
                        "OUT_OF_STOCK",
                        "Item ${item.productName} is out of stock",
                        mapOf("items" to item.productId),
                    )
                }
                val newStock = productRow[ProductsTable.stock] - item.quantity
                ProductsTable.update({ ProductsTable.id eq uuidFrom(item.productId) }) {
                    it[ProductsTable.stock] = newStock
                }
            }

            val orderId = uuid()
            val paymentId = uuid()
            val total = orderItems.fold(BigDecimal.ZERO) { sum, item -> sum + item.priceSnapshot * item.quantity.toBigDecimal() }
            val orderNumber = exec("SELECT NEXTVAL('order_number_seq')") { rs ->
                rs.next()
                rs.getInt(1)
            } ?: throw ApiException(HttpStatusCode.InternalServerError, "INTERNAL_ERROR", "Failed to generate order number")
            OrdersTable.insert {
                it[OrdersTable.id] = uuidFrom(orderId)
                it[OrdersTable.number] = orderNumber
                it[OrdersTable.userId] = uuidFrom(userId)
                it[OrdersTable.status] = OrderStatus.CREATED.name
                it[OrdersTable.totalAmount] = total
                it[OrdersTable.deliveryAddressId] = uuidFrom(request.deliveryAddressId)
                it[OrdersTable.paymentId] = uuidFrom(paymentId)
                it[OrdersTable.createdAt] = now()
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
            CartItemsTable.deleteWhere { CartItemsTable.userId eq uuidFrom(userId) }
            OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.single().toOrderDto()
        }
    }

    fun listOrders(userId: String, page: Int, size: Int, status: String?): PageResponse<OrderDto> = locked {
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
            val items = sorted.limit(safeSize).offset((safePage * safeSize).toLong())
                .map { it.toOrderDto() }
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    fun getOrder(userId: String, orderId: String): OrderDto = locked {
        transaction {
            val row = OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ORDER_NOT_FOUND", "Order not found")
            if (row[OrdersTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "ORDER_FORBIDDEN", "Order belongs to another user")
            }
            row.toOrderDto()
        }
    }

    fun cancelOrder(userId: String, orderId: String): OrderDto = locked {
        transaction {
            val row = OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ORDER_NOT_FOUND", "Order not found")
            if (row[OrdersTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "ORDER_FORBIDDEN", "Order belongs to another user")
            }
            val currentStatus = OrderStatus.valueOf(row[OrdersTable.status])
            if (currentStatus != OrderStatus.CREATED && currentStatus != OrderStatus.PAID) {
                throw ApiException(HttpStatusCode.Conflict, "CANCEL_NOT_ALLOWED", "Order cannot be cancelled")
            }
            // Возврат товара на склад
            OrderItemsTable.selectAll().where { OrderItemsTable.orderId eq uuidFrom(orderId) }.forEach { itemRow ->
                val productRow = ProductsTable.selectAll().where { ProductsTable.id eq itemRow[OrderItemsTable.productId] }.single()
                val restoredStock = productRow[ProductsTable.stock] + itemRow[OrderItemsTable.quantity]
                ProductsTable.update({ ProductsTable.id eq itemRow[OrderItemsTable.productId] }) {
                    it[ProductsTable.stock] = restoredStock
                }
            }
            OrdersTable.update({ OrdersTable.id eq uuidFrom(orderId) }) {
                it[OrdersTable.status] = OrderStatus.CANCELLED.name
            }
            // Платёж: CAPTURED/AUTHORIZED → REFUNDED, PENDING → CANCELLED
            row[OrdersTable.paymentId]?.let { paymentId ->
                val paymentRow = PaymentsTable.selectAll().where { PaymentsTable.id eq paymentId }.singleOrNull()
                if (paymentRow != null) {
                    val paymentStatus = PaymentStatus.valueOf(paymentRow[PaymentsTable.status])
                    val nextPaymentStatus = if (paymentStatus == PaymentStatus.CAPTURED || paymentStatus == PaymentStatus.AUTHORIZED) {
                        PaymentStatus.REFUNDED
                    } else {
                        PaymentStatus.CANCELLED
                    }
                    PaymentsTable.update({ PaymentsTable.id eq paymentId }) {
                        it[PaymentsTable.status] = nextPaymentStatus.name
                    }
                }
            }
            OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.single().toOrderDto()
        }
    }

    fun getAddresses(userId: String): List<AddressDto> = locked {
        transaction {
            AddressesTable.selectAll().where { AddressesTable.userId eq uuidFrom(userId) }
                .map { it.toAddressDto() }
        }
    }

    fun createAddress(userId: String, request: UpsertAddressRequest): AddressDto = locked {
        transaction {
            val addressId = uuid()
            AddressesTable.insert {
                it[AddressesTable.id] = uuidFrom(addressId)
                it[AddressesTable.userId] = uuidFrom(userId)
                it[AddressesTable.city] = request.city.trim()
                it[AddressesTable.street] = request.street.trim()
                it[AddressesTable.house] = request.house.trim()
                it[AddressesTable.apartment] = request.apartment.trim()
                it[AddressesTable.comment] = request.comment?.trim()
            }
            // Первый адрес становится адресом по умолчанию
            val user = requireUser(userId)
            if (user.defaultAddressId == null) {
                UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                    it[UsersTable.defaultAddressId] = uuidFrom(addressId)
                }
            }
            AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.single().toAddressDto()
        }
    }

    fun updateAddress(userId: String, addressId: String, request: UpsertAddressRequest): AddressDto = locked {
        transaction {
            val row = AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
            if (row[AddressesTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "ADDRESS_FORBIDDEN", "Address belongs to another user")
            }
            AddressesTable.update({ AddressesTable.id eq uuidFrom(addressId) }) {
                it[AddressesTable.city] = request.city.trim()
                it[AddressesTable.street] = request.street.trim()
                it[AddressesTable.house] = request.house.trim()
                it[AddressesTable.apartment] = request.apartment.trim()
                it[AddressesTable.comment] = request.comment?.trim()
            }
            AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.single().toAddressDto()
        }
    }

    fun deleteAddress(userId: String, addressId: String) = locked {
        transaction {
            val row = AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
            if (row[AddressesTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "ADDRESS_FORBIDDEN", "Address belongs to another user")
            }
            val isInActiveOrder = OrdersTable.selectAll().where {
                (OrdersTable.deliveryAddressId eq uuidFrom(addressId)) and
                    (OrdersTable.status neq OrderStatus.CANCELLED.name) and
                    (OrdersTable.status neq OrderStatus.COMPLETED.name)
            }.any()
            if (isInActiveOrder) {
                throw ApiException(HttpStatusCode.Conflict, "ADDRESS_IN_USE", "Address is used by active order")
            }
            AddressesTable.deleteWhere { AddressesTable.id eq uuidFrom(addressId) }
            val user = requireUser(userId)
            if (user.defaultAddressId == addressId) {
                UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                    it[UsersTable.defaultAddressId] = null
                }
            }
        }
    }

    fun getPayment(userId: String, paymentId: String): PaymentDto = locked {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            if (row[PaymentsTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "PAYMENT_FORBIDDEN", "Payment belongs to another user")
            }
            row.toPaymentDto()
        }
    }

    fun confirmPayment(userId: String, paymentId: String): PaymentConfirmResponse = locked {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            if (row[PaymentsTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "PAYMENT_FORBIDDEN", "Payment belongs to another user")
            }
            val method = PaymentMethod.valueOf(row[PaymentsTable.method])
            val transactionId = if (method == PaymentMethod.ON_DELIVERY) "cash-${uuid()}" else "pay-${uuid()}"
            PaymentsTable.update({ PaymentsTable.id eq uuidFrom(paymentId) }) {
                it[PaymentsTable.status] = PaymentStatus.AUTHORIZED.name
                it[PaymentsTable.transactionId] = transactionId
            }
            PaymentConfirmResponse(
                paymentId = paymentId,
                status = PaymentStatus.AUTHORIZED,
                paymentUrl = if (method == PaymentMethod.ON_DELIVERY) null else "https://payments.local/checkout/$paymentId",
            )
        }
    }

    fun paymentWebhook(request: PaymentWebhookRequest) = locked {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(request.paymentId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            val nextStatus = when (request.status) {
                PaymentWebhookStatus.CAPTURED -> PaymentStatus.CAPTURED
                PaymentWebhookStatus.FAILED -> PaymentStatus.FAILED
            }
            PaymentsTable.update({ PaymentsTable.id eq uuidFrom(request.paymentId) }) {
                it[PaymentsTable.status] = nextStatus.name
                request.transactionId?.let { txId -> it[PaymentsTable.transactionId] = txId }
            }
            if (nextStatus == PaymentStatus.CAPTURED) {
                OrdersTable.update({ OrdersTable.id eq row[PaymentsTable.orderId] }) {
                    it[OrdersTable.status] = OrderStatus.PAID.name
                }
            }
        }
    }

    fun refundPayment(paymentId: String): PaymentDto = locked {
        transaction {
            PaymentsTable.update({ PaymentsTable.id eq uuidFrom(paymentId) }) {
                it[PaymentsTable.status] = PaymentStatus.REFUNDED.name
            }
            PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.single().toPaymentDto()
        }
    }

    fun getReviews(productId: String, page: Int, size: Int): PageResponse<ReviewDto> = locked {
        transaction {
            activeProduct(productId)
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            val query = ReviewsTable.selectAll().where { ReviewsTable.productId eq uuidFrom(productId) }
            val totalItems = query.count()
            val sorted = query.orderBy(ReviewsTable.createdAt to SortOrder.DESC)
                .limit(safeSize).offset((safePage * safeSize).toLong())
            val items = sorted.map { row ->
                val userRow = UsersTable.selectAll().where { UsersTable.id eq row[ReviewsTable.userId] }.single()
                ReviewDto(
                    id = row[ReviewsTable.id].toString(),
                    userId = row[ReviewsTable.userId].toString(),
                    authorName = userRow[UsersTable.fullName],
                    productId = productId,
                    rating = row[ReviewsTable.rating],
                    text = row[ReviewsTable.text],
                    createdAt = row[ReviewsTable.createdAt],
                )
            }
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    fun createReview(userId: String, productId: String, request: CreateReviewRequest): ReviewDto = locked {
        activeProduct(productId)
        if (request.rating !in 1..5 || request.text.length > 2000) {
            throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Invalid review")
        }
        transaction {
            val existing = ReviewsTable.selectAll().where {
                (ReviewsTable.userId eq uuidFrom(userId)) and (ReviewsTable.productId eq uuidFrom(productId))
            }.singleOrNull()
            if (existing != null) {
                throw ApiException(HttpStatusCode.Conflict, "REVIEW_EXISTS", "Review already exists")
            }
            val hasCompletedOrder = OrdersTable.selectAll().where {
                (OrdersTable.userId eq uuidFrom(userId)) and (OrdersTable.status eq OrderStatus.COMPLETED.name)
            }.any { orderRow ->
                OrderItemsTable.selectAll().where {
                    (OrderItemsTable.orderId eq orderRow[OrdersTable.id]) and (OrderItemsTable.productId eq uuidFrom(productId))
                }.any()
            }
            if (!hasCompletedOrder) {
                throw ApiException(HttpStatusCode.Forbidden, "PURCHASE_REQUIRED", "Completed purchase is required")
            }
            val reviewId = uuid()
            ReviewsTable.insert {
                it[ReviewsTable.id] = uuidFrom(reviewId)
                it[ReviewsTable.userId] = uuidFrom(userId)
                it[ReviewsTable.productId] = uuidFrom(productId)
                it[ReviewsTable.rating] = request.rating
                it[ReviewsTable.text] = request.text.trim()
                it[ReviewsTable.createdAt] = now()
            }
            recalculateRating(productId)
            val user = requireUser(userId)
            ReviewDto(reviewId, userId, user.fullName, productId, request.rating, request.text.trim(), now())
        }
    }

    fun deleteReview(user: UserRecord, reviewId: String) = locked {
        transaction {
            val row = ReviewsTable.selectAll().where { ReviewsTable.id eq uuidFrom(reviewId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "REVIEW_NOT_FOUND", "Review not found")
            if (row[ReviewsTable.userId].toString() != user.id && !user.isAdmin) {
                throw ApiException(HttpStatusCode.Forbidden, "REVIEW_FORBIDDEN", "Review belongs to another user")
            }
            val productId = row[ReviewsTable.productId].toString()
            ReviewsTable.deleteWhere { ReviewsTable.id eq uuidFrom(reviewId) }
            recalculateRating(productId)
        }
    }

    private fun activeProduct(productId: String): ProductRecord {
        return transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            if (!row[ProductsTable.isActive]) {
                throw ApiException(HttpStatusCode.BadRequest, "PRODUCT_INACTIVE", "Product is not available")
            }
            row.toProductRecord()
        }
    }

    private fun categoryWithDescendants(categoryId: String): Set<String> {
        val allCategories = CategoriesTable.selectAll().map { it.toCategoryDto() }
        val result = linkedSetOf(categoryId)
        var changed = true
        while (changed) {
            changed = false
            allCategories.filter { it.parentId in result && it.id !in result }.forEach {
                result += it.id
                changed = true
            }
        }
        return result
    }

    private fun buildCart(userId: String): CartDto {
        return transaction {
            val items = CartItemsTable.selectAll().where { CartItemsTable.userId eq uuidFrom(userId) }.map { row ->
                val productId = row[CartItemsTable.productId].toString()
                val product = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull()
                if (product != null && product[ProductsTable.isActive]) {
                    val pr = product.toProductRecord()
                    CartItemDto(productId, pr.name, row[CartItemsTable.quantity], pr.salePrice(), pr.imageUrls.firstOrNull())
                } else {
                    val name = product?.let { it[ProductsTable.name] } ?: productId
                    val price = product?.let { p ->
                        val pr = p.toProductRecord()
                        pr.salePrice()
                    } ?: BigDecimal.ZERO
                    CartItemDto(productId, name, row[CartItemsTable.quantity], price,
                        product?.let { p -> p.toProductRecord().imageUrls.firstOrNull() }, isAvailable = false)
                }
            }
            val total = items.filter { it.isAvailable }.fold(BigDecimal.ZERO) { sum, item -> sum + item.priceSnapshot * item.quantity.toBigDecimal() }
            CartDto(id = userId, userId = userId, items = items, totalAmount = total, updatedAt = now())
        }
    }

    private fun recalculateRating(productId: String) {
        val productRow = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull() ?: return
        val reviews = ReviewsTable.selectAll().where { ReviewsTable.productId eq uuidFrom(productId) }.toList()
        val rating = if (reviews.isEmpty()) 0.0 else reviews.map { it[ReviewsTable.rating] }.average()
        ProductsTable.update({ ProductsTable.id eq uuidFrom(productId) }) {
            it[ProductsTable.rating] = rating
        }
    }

    private fun requireUser(userId: String): UserRecord =
        UsersTable.selectAll().where { UsersTable.id eq uuidFrom(userId) }.singleOrNull()?.toUserRecord()
            ?: throw ApiException(HttpStatusCode.NotFound, "USER_NOT_FOUND", "User not found")

    private fun requireConfiguredAuthBackend() {
        if (keycloak == null && !localAuthEnabled) {
            throw ApiException(
                HttpStatusCode.BadGateway,
                "KEYCLOAK_NOT_CONFIGURED",
                "Keycloak is required unless AUTH_BACKEND=local is set",
            )
        }
    }

    private fun <T> locked(block: () -> T): T = synchronized(this) { block() }
}

// Extension functions to convert ResultRow to records/DTOs

private fun org.jetbrains.exposed.sql.ResultRow.toCategoryDto(): CategoryDto = CategoryDto(
    id = this[CategoriesTable.id].toString(),
    name = this[CategoriesTable.name],
    parentId = this[CategoriesTable.parentId]?.toString(),
    iconUrl = this[CategoriesTable.iconUrl],
    sortOrder = this[CategoriesTable.sortOrder],
)

private fun org.jetbrains.exposed.sql.ResultRow.toUserRecord(): UserRecord = UserRecord(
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

private fun org.jetbrains.exposed.sql.ResultRow.toProductRecord(): ProductRecord {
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

private fun org.jetbrains.exposed.sql.ResultRow.toProductDto(): ProductDto = toProductRecord().toDto()

private fun org.jetbrains.exposed.sql.ResultRow.toPinRecord(): DevicePinRecord = DevicePinRecord(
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

private fun org.jetbrains.exposed.sql.ResultRow.toAddressDto(): AddressDto = AddressDto(
    id = this[AddressesTable.id].toString(),
    userId = this[AddressesTable.userId].toString(),
    city = this[AddressesTable.city],
    street = this[AddressesTable.street],
    house = this[AddressesTable.house],
    apartment = this[AddressesTable.apartment],
    comment = this[AddressesTable.comment],
)

private fun org.jetbrains.exposed.sql.ResultRow.toOrderDto(): OrderDto {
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
        createdAt = this[OrdersTable.createdAt],
        comment = this[OrdersTable.comment],
    )
}

private fun org.jetbrains.exposed.sql.ResultRow.toPaymentDto(): PaymentDto = PaymentDto(
    id = this[PaymentsTable.id].toString(),
    orderId = this[PaymentsTable.orderId].toString(),
    method = PaymentMethod.valueOf(this[PaymentsTable.method]),
    status = PaymentStatus.valueOf(this[PaymentsTable.status]),
    amount = this[PaymentsTable.amount],
    transactionId = this[PaymentsTable.transactionId],
)

// UUID helpers
private fun uuidFrom(id: String): java.util.UUID = java.util.UUID.fromString(id)

private fun parseUuid(id: String): java.util.UUID =
    runCatching { java.util.UUID.fromString(id) }.getOrElse {
        throw ApiException(HttpStatusCode.BadRequest, "INVALID_UUID", "Invalid UUID: $id")
    }

private fun isAdminEmail(email: String): Boolean {
    val configured = System.getProperty("shopkmp.admin.emails")
        ?: System.getenv("ADMIN_EMAILS")
        ?: return false
    return email in configured.split(",").map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
}

private fun authBackendMode(): String =
    (System.getProperty("shopkmp.auth.backend") ?: System.getenv("AUTH_BACKEND") ?: "keycloak")
        .trim()
        .lowercase()

private fun validateEmail(email: String) {
    val regex = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    if (!regex.matches(email.trim())) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Invalid email")
    }
}

private val e164Regex = Regex("^\\+[1-9]\\d{7,14}$")

private fun validatePhone(phone: String) {
    if (!e164Regex.matches(phone.trim())) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Phone must be in E.164 format")
    }
}

private fun validatePassword(password: String) {
    if (password.length < 8) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password must contain at least 8 characters")
    }
}

private val trivialPins = setOf(
    "1234", "2345", "3456", "4567", "5678", "6789",
    "4321", "5432", "6543", "7654", "8765", "9876",
    "0123", "3210", "123456", "654321", "012345", "543210",
)

private fun validatePin(pin: String) {
    val isValid = pin.length in 4..6 &&
        pin.all { it.isDigit() } &&
        pin.toSet().size > 1 &&
        pin !in trivialPins
    if (!isValid) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must contain 4-6 non-trivial digits")
    }
}

private fun productImageUrl(fileName: String): String {
    return "/images/products/$fileName"
}

private fun <T> List<T>.page(page: Int, size: Int): PageResponse<T> {
    val safePage = page.coerceAtLeast(0)
    val safeSize = size.coerceIn(1, 100)
    val from = (safePage * safeSize).coerceAtMost(this.size)
    val to = (from + safeSize).coerceAtMost(this.size)
    val totalPages = if (isEmpty()) 0 else ceil(this.size.toDouble() / safeSize).toInt()
    return PageResponse(subList(from, to), safePage, safeSize, totalPages, this.size)
}
