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
import org.jetbrains.exposed.sql.transactions.transaction

// ShopStore — слой доступа к данным через Exposed (PostgreSQL).
// Методы выполняются в транзакциях, состояние хранится в БД (Flyway-миграции).
internal class ShopStore {
    private val keycloak = KeycloakAuthBackend.fromEnvironment()
    private val localAuthEnabled = authBackendMode() == "local"
    private val sessions = TokenService()
    @Volatile private var categoryTreeCache: Pair<Instant, Map<String, Set<String>>>? = null
    private val categoryTreeTtlSeconds = 300L
    private val categoryTreeLock = Any()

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
            val userId = uuid()
            kc.createKeycloakUser(request, userId)
            try {
                transaction {
                    UsersTable.insert {
                        it[UsersTable.id] = uuidFrom(userId)
                        it[UsersTable.email] = email
                        it[UsersTable.passwordHash] = ""
                        it[UsersTable.fullName] = request.fullName.trim()
                        it[UsersTable.phone] = request.phone.trim()
                        it[UsersTable.avatarUrl] = null
                        it[UsersTable.defaultAddressId] = null
                        it[UsersTable.isAdmin] = isAdminEmail(email)
                        it[UsersTable.createdAt] = nowInstant()
                    }
                }
            } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                runCatching { kc.deleteKeycloakUser(userId) }
                throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
            } catch (e: Exception) {
                runCatching { kc.deleteKeycloakUser(userId) }
                throw e
            }
            try {
                kc.login(LoginRequest(request.email, request.password), userId)
            } catch (e: Exception) {
                runCatching { kc.deleteKeycloakUser(userId) }
                transaction {
                    UsersTable.deleteWhere { UsersTable.id eq uuidFrom(userId) }
                }
                throw e
            }
        } else {
            val userId = try {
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
                        it[UsersTable.isAdmin] = isAdminEmail(email)
                        it[UsersTable.createdAt] = nowInstant()
                    }
                    newUserId
                }
            } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
            }
            sessions.issue(userId).toResponse(userId)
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
        if (keycloak != null && refreshToken != null) {
            keycloak.logout(refreshToken)
        } else {
            sessions.logout(userId, refreshToken)
        }
    }

    suspend fun userByAccessToken(accessToken: String): UserRecord = withContext(Dispatchers.IO) {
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
                        createdAt = nowInstant(),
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

    suspend fun userDto(userId: String): UserDto = withContext(Dispatchers.IO) {
        transaction { requireUser(userId).toDto() }
    }

    suspend fun sessionResponse(userId: String, deviceId: String?): SessionResponse = withContext(Dispatchers.IO) {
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

    suspend fun updateProfile(userId: String, request: UpdateProfileRequest): UserDto = withContext(Dispatchers.IO) {
        if (request.email != null) {
            throw ApiException(HttpStatusCode.BadRequest, "EMAIL_CHANGE_NOT_ALLOWED", "Email cannot be changed here")
        }
        validatePhone(request.phone)
        if (request.fullName.trim().isEmpty() || request.fullName.trim().length > 255) {
            throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Full name must be 1-255 characters")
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

    suspend fun updateAvatar(userId: String, avatarUrl: String): UserDto = withContext(Dispatchers.IO) {
        validateAvatarUrl(avatarUrl)
        transaction {
            UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                it[UsersTable.avatarUrl] = avatarUrl.trim()
            }
            requireUser(userId).toDto()
        }
    }

    suspend fun changePassword(userId: String, request: ChangePasswordRequest) = withContext(Dispatchers.IO) {
        validatePassword(request.newPassword)
        val user = transaction { requireUser(userId) }
        if (keycloak != null) {
            keycloak.login(LoginRequest(user.email, request.oldPassword), user.id)
            keycloak.changePassword(userId, request.newPassword)
            keycloak.logoutAllSessions(userId)
            return@withContext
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

    suspend fun createPin(userId: String, request: PinSetRequest) = withContext(Dispatchers.IO) {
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
                it[DevicePinsTable.createdAt] = nowInstant()
                it[DevicePinsTable.lastUsedAt] = nowInstant()
            }
        }
    }

    suspend fun loginByPin(request: PinLoginRequest): TokenResponse = withContext(Dispatchers.IO) {
        val deviceId = parseUuid(request.deviceId)
        var errorToThrow: ApiException? = null
        var succeededUserId: String? = null
        transaction {
            val row = DevicePinsTable.selectAll().where { DevicePinsTable.deviceId eq deviceId }.forUpdate().firstOrNull()
                ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "PIN is not set")
            val rec = row.toPinRecord()
            rec.lockedUntil?.let { lockedUntil ->
                if (lockedUntil.isAfter(Instant.now())) {
                    errorToThrow = ApiException(
                        HttpStatusCode(423, "Locked"),
                        "PIN_LOCKED",
                        "PIN is locked",
                        mapOf("lockedUntil" to lockedUntil.toString()),
                    )
                    return@transaction
                }
            }
            if (!PinHashes.verify(request.pin, rec.pinHash)) {
                val failedAttempts = rec.failedAttempts + 1
                val attemptsLeft = 5 - failedAttempts
                if (failedAttempts >= 5) {
                    val lockCount = rec.lockCount + 1
                    if (lockCount >= 3) {
                        DevicePinsTable.deleteWhere { DevicePinsTable.id eq uuidFrom(rec.id) }
                        errorToThrow = ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "PIN has been removed")
                    } else {
                        val lockedUntil = Instant.now().plusSeconds(300).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
                        DevicePinsTable.update({ DevicePinsTable.id eq uuidFrom(rec.id) }) {
                            it[DevicePinsTable.failedAttempts] = 0
                            it[DevicePinsTable.lockCount] = lockCount
                            it[DevicePinsTable.lockedUntil] = lockedUntil
                        }
                        errorToThrow = ApiException(
                            HttpStatusCode(423, "Locked"),
                            "PIN_LOCKED",
                            "PIN is locked",
                            mapOf("lockedUntil" to lockedUntil.toString()),
                        )
                    }
                } else {
                    DevicePinsTable.update({ DevicePinsTable.id eq uuidFrom(rec.id) }) {
                        it[DevicePinsTable.failedAttempts] = failedAttempts
                    }
                    errorToThrow = ApiException(
                        HttpStatusCode.Unauthorized,
                        "INVALID_PIN",
                        "Invalid PIN",
                        mapOf("attemptsLeft" to attemptsLeft.toString()),
                    )
                }
            } else {
                DevicePinsTable.update({ DevicePinsTable.id eq uuidFrom(rec.id) }) {
                    it[DevicePinsTable.failedAttempts] = 0
                    it[DevicePinsTable.lockCount] = 0
                    it[DevicePinsTable.lockedUntil] = null
                    it[DevicePinsTable.lastUsedAt] = nowInstant()
                }
                succeededUserId = rec.userId
            }
        }
        errorToThrow?.let { throw it }
        val userId = succeededUserId ?: error("unreachable")
        keycloak?.tokenExchange(userId) ?: sessions.issue(userId).toResponse(userId)
    }

    suspend fun changePin(userId: String, request: PinChangeRequest) = withContext(Dispatchers.IO) {
        validatePin(request.newPin)
        val deviceId = parseUuid(request.deviceId)
        transaction {
            val row = DevicePinsTable.selectAll().where {
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq deviceId)
            }.singleOrNull() ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "PIN is not set")
            if (!PinHashes.verify(request.currentPin, row[DevicePinsTable.pinHash])) {
                throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "Invalid PIN")
            }
            DevicePinsTable.update({
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq deviceId)
            }) {
                it[DevicePinsTable.pinHash] = PinHashes.hash(request.newPin)
                it[DevicePinsTable.failedAttempts] = 0
                it[DevicePinsTable.lockCount] = 0
                it[DevicePinsTable.lockedUntil] = null
            }
        }
    }

    suspend fun deletePin(userId: String, deviceId: String) = withContext(Dispatchers.IO) {
        val devId = parseUuid(deviceId)
        transaction {
            val deleted = DevicePinsTable.deleteWhere {
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq devId)
            }
            if (deleted == 0) throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "PIN is not set")
        }
    }

    suspend fun getPinDevices(userId: String): List<DevicePinDto> = withContext(Dispatchers.IO) {
        transaction {
                DevicePinsTable.selectAll().where { DevicePinsTable.userId eq uuidFrom(userId) }.map { row ->
                    DevicePinDto.from(row.toPinRecord())
                }
        }
    }

    suspend fun getCategories(parentId: String?): List<CategoryDto> = withContext(Dispatchers.IO) {
        transaction {
            CategoriesTable.selectAll().where {
                if (parentId == null) CategoriesTable.parentId.isNull()
                else CategoriesTable.parentId eq uuidFrom(parentId)
            }.orderBy(CategoriesTable.sortOrder).map { it.toCategoryDto() }
        }
    }

    suspend fun getCategory(id: String): CategoryDto = withContext(Dispatchers.IO) {
        transaction {
            CategoriesTable.selectAll().where { CategoriesTable.id eq uuidFrom(id) }.singleOrNull()?.toCategoryDto()
                ?: throw ApiException(HttpStatusCode.NotFound, "CATEGORY_NOT_FOUND", "Category not found")
        }
    }

    suspend fun getProduct(id: String): ProductDto = withContext(Dispatchers.IO) {
        transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(id) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            if (!row[ProductsTable.isActive]) {
                throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            }
            row.toProductDto()
        }
    }

    suspend fun listProducts(categoryId: String?, page: Int, size: Int, sort: String?): PageResponse<ProductSummaryDto> = withContext(Dispatchers.IO) {
        transaction {
            val categoryFilter = categoryId?.let(::categoryWithDescendants)
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            var base = ProductsTable.selectAll().where { ProductsTable.isActive eq true }
            if (categoryFilter != null) {
                val categoryUuids = categoryFilter.map { uuidFrom(it) }
                base = base.andWhere { ProductsTable.categoryId inList categoryUuids }
            }
            val totalItems = base.count()
            val sorted = when (sort) {
                "price_asc" -> base.orderBy(coalesce(ProductsTable.discountPrice, ProductsTable.price) to SortOrder.ASC)
                "price_desc" -> base.orderBy(coalesce(ProductsTable.discountPrice, ProductsTable.price) to SortOrder.DESC)
                "rating" -> base.orderBy(ProductsTable.rating to SortOrder.DESC)
                "new" -> base.orderBy(ProductsTable.createdAt to SortOrder.DESC)
                else -> base.orderBy(ProductsTable.name to SortOrder.ASC)
            }
            val rows = sorted.limit(safeSize).offset((safePage * safeSize).toLong()).toList()
            val items = rows.toProductRecords().map { it.toSummaryDto() }
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    suspend fun searchProducts(
        q: String,
        categoryId: String?,
        priceMin: BigDecimal?,
        priceMax: BigDecimal?,
        page: Int,
        size: Int,
    ): PageResponse<ProductSummaryDto> = withContext(Dispatchers.IO) {
        val normalized = q.trim().lowercase()
        transaction {
            val categoryFilter = categoryId?.let(::categoryWithDescendants)
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            var base = ProductsTable.selectAll().where { ProductsTable.isActive eq true }
            if (categoryFilter != null) {
                val categoryUuids = categoryFilter.map { uuidFrom(it) }
                base = base.andWhere { ProductsTable.categoryId inList categoryUuids }
            }
            if (normalized.isNotBlank()) {
                base = base.andWhere {
                    (ProductsTable.name.lowerCase() like "%$normalized%") or
                        (ProductsTable.description.lowerCase() like "%$normalized%")
                }
            }
            if (priceMin != null) {
                base = base.andWhere { coalesce(ProductsTable.discountPrice, ProductsTable.price) greaterEq priceMin }
            }
            if (priceMax != null) {
                base = base.andWhere { coalesce(ProductsTable.discountPrice, ProductsTable.price) lessEq priceMax }
            }
            val totalItems = base.count()
            val rows = base.orderBy(ProductsTable.rating to SortOrder.DESC)
                .limit(safeSize).offset((safePage * safeSize).toLong())
                .toList()
            val items = rows.toProductRecords().map { it.toSummaryDto() }
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    suspend fun popularProducts(limit: Int): List<ProductSummaryDto> = withContext(Dispatchers.IO) {
        transaction {
            val limitSafe = limit.coerceIn(1, 50)
            val thirtyDaysAgo = Instant.now().minusSeconds(30L * 86400L)
            val salesMap = (OrderItemsTable innerJoin OrdersTable)
                .select(OrderItemsTable.productId, OrderItemsTable.quantity.sum())
                .where {
                    (OrdersTable.status inList listOf(OrderStatus.COMPLETED.name, OrderStatus.PAID.name)) and
                        (OrdersTable.createdAt greaterEq thirtyDaysAgo)
                }
                .groupBy(OrderItemsTable.productId)
                .associate { row ->
                    row[OrderItemsTable.productId] to (row[OrderItemsTable.quantity.sum()]?.toInt() ?: 0)
                }
            val candidates = ProductsTable.selectAll()
                .where { ProductsTable.isActive eq true }
                .orderBy(ProductsTable.soldLast30Days to SortOrder.DESC)
                .limit(limitSafe * 3)
                .toList()
                .toProductRecords()
            val sorted = candidates.sortedByDescending { product ->
                salesMap[java.util.UUID.fromString(product.id)] ?: product.soldLast30Days
            }.take(limitSafe)
            sorted.map { it.toSummaryDto() }
        }
    }

    suspend fun patchStock(productId: String, delta: Int): ProductDto = withContext(Dispatchers.IO) {
        transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.forUpdate().singleOrNull()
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

    suspend fun getCart(userId: String): CartDto = withContext(Dispatchers.IO) { buildCart(userId) }

    suspend fun addCartItem(userId: String, request: AddCartItemRequest): CartDto = withContext(Dispatchers.IO) {
        if (request.quantity <= 0) {
            throw ApiException(HttpStatusCode.BadRequest, "INVALID_QUANTITY", "Quantity must be positive")
        }
        transaction {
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
        }
        buildCart(userId)
    }

    suspend fun updateCartItem(userId: String, productId: String, request: UpdateCartItemRequest): CartDto = withContext(Dispatchers.IO) {
        transaction {
            val product = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            if (!product[ProductsTable.isActive]) {
                throw ApiException(HttpStatusCode.BadRequest, "PRODUCT_INACTIVE", "Product is not available")
            }
            if (request.quantity <= 0) {
                CartItemsTable.deleteWhere {
                    (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(productId))
                }
            } else {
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
                    CartItemsTable.insert {
                        it[CartItemsTable.userId] = uuidFrom(userId)
                        it[CartItemsTable.productId] = uuidFrom(productId)
                        it[CartItemsTable.quantity] = request.quantity
                        it[CartItemsTable.priceSnapshot] = product[ProductsTable.discountPrice] ?: product[ProductsTable.price]
                    }
                }
            }
        }
        buildCart(userId)
    }

    suspend fun removeCartItem(userId: String, productId: String): CartDto = withContext(Dispatchers.IO) {
        transaction {
            CartItemsTable.deleteWhere {
                (CartItemsTable.userId eq uuidFrom(userId)) and (CartItemsTable.productId eq uuidFrom(productId))
            }
        }
        buildCart(userId)
    }

    suspend fun clearCart(userId: String) = withContext(Dispatchers.IO) {
        transaction {
            CartItemsTable.deleteWhere { CartItemsTable.userId eq uuidFrom(userId) }
        }
    }

    suspend fun createOrder(userId: String, request: CreateOrderRequest): OrderDto = withContext(Dispatchers.IO) {
        transaction {
            val cartItems = CartItemsTable.selectAll().where { CartItemsTable.userId eq uuidFrom(userId) }.forUpdate().toList()
            if (cartItems.isEmpty()) {
                throw ApiException(HttpStatusCode.BadRequest, "CART_IS_EMPTY", "Cart is empty")
            }
            val address = AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(request.deliveryAddressId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
            if (address[AddressesTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "ADDRESS_FORBIDDEN", "Address belongs to another user")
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

            val orderItems = cartItems.map { row ->
                val productId = row[CartItemsTable.productId]
                val productRow = productsById[productId]
                    ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
                val stock = productRow[ProductsTable.stock]
                val quantity = row[CartItemsTable.quantity]
                if (stock < quantity) {
                    throw ApiException(
                        HttpStatusCode.Conflict,
                        "OUT_OF_STOCK",
                        "Item ${productRow[ProductsTable.name]} is out of stock",
                        mapOf("items" to productId.toString()),
                    )
                }
                val price = productRow[ProductsTable.discountPrice] ?: productRow[ProductsTable.price]
                ProductsTable.update({ ProductsTable.id eq productId }) {
                    it[ProductsTable.stock] = stock - quantity
                }
                OrderItemDto(productId.toString(), productRow[ProductsTable.name], quantity, price)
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
            OrdersTable.selectAll().where { OrdersTable.id eq uuidFrom(orderId) }.single().toOrderDto()
        }
    }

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

    suspend fun cancelOrder(userId: String, orderId: String): OrderDto = withContext(Dispatchers.IO) {
        transaction {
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

    private fun returnOrderStock(orderId: String) {
        OrderItemsTable.selectAll().where { OrderItemsTable.orderId eq uuidFrom(orderId) }.forEach { itemRow ->
            val productRow = ProductsTable.selectAll().where { ProductsTable.id eq itemRow[OrderItemsTable.productId] }.forUpdate().single()
            val restoredStock = productRow[ProductsTable.stock] + itemRow[OrderItemsTable.quantity]
            ProductsTable.update({ ProductsTable.id eq itemRow[OrderItemsTable.productId] }) {
                it[ProductsTable.stock] = restoredStock
            }
        }
    }

    suspend fun cancelExpiredOrders(olderThanMinutes: Int): Int = withContext(Dispatchers.IO) {
        transaction {
            val cutoff = Instant.now().minusSeconds(olderThanMinutes * 60L)
            val expiredRows = OrdersTable.selectAll()
                .where {
                    (OrdersTable.status eq OrderStatus.CREATED.name) and
                        (OrdersTable.createdAt less cutoff)
                }
                .forUpdate()
                .toList()
            expiredRows.forEach { row ->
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
            }
            expiredRows.size
        }
    }

    suspend fun getAddresses(userId: String): List<AddressDto> = withContext(Dispatchers.IO) {
        transaction {
            AddressesTable.selectAll().where { AddressesTable.userId eq uuidFrom(userId) }
                .map { it.toAddressDto() }
        }
    }

    suspend fun createAddress(userId: String, request: UpsertAddressRequest): AddressDto = withContext(Dispatchers.IO) {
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

    suspend fun updateAddress(userId: String, addressId: String, request: UpsertAddressRequest): AddressDto = withContext(Dispatchers.IO) {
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

    suspend fun deleteAddress(userId: String, addressId: String) = withContext(Dispatchers.IO) {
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

    suspend fun getPayment(userId: String, paymentId: String): PaymentDto = withContext(Dispatchers.IO) {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            if (row[PaymentsTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "PAYMENT_FORBIDDEN", "Payment belongs to another user")
            }
            row.toPaymentDto()
        }
    }

    suspend fun confirmPayment(userId: String, paymentId: String): PaymentConfirmResponse = withContext(Dispatchers.IO) {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            if (row[PaymentsTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "PAYMENT_FORBIDDEN", "Payment belongs to another user")
            }
            val currentStatus = PaymentStatus.valueOf(row[PaymentsTable.status])
            if (currentStatus != PaymentStatus.PENDING) {
                throw ApiException(HttpStatusCode.Conflict, "INVALID_PAYMENT_STATUS", "Payment must be in PENDING status")
            }
            val method = PaymentMethod.valueOf(row[PaymentsTable.method])
            when (method) {
                PaymentMethod.ON_DELIVERY -> {
                    val transactionId = "cash-${uuid()}"
                    PaymentsTable.update({ PaymentsTable.id eq uuidFrom(paymentId) }) {
                        it[PaymentsTable.status] = PaymentStatus.CAPTURED.name
                        it[PaymentsTable.transactionId] = transactionId
                    }
                    OrdersTable.update({ OrdersTable.id eq row[PaymentsTable.orderId] }) {
                        it[OrdersTable.status] = OrderStatus.PAID.name
                    }
                    PaymentConfirmResponse(
                        paymentId = paymentId,
                        status = PaymentStatus.CAPTURED,
                        paymentUrl = null,
                    )
                }
                else -> {
                    val transactionId = "pay-${uuid()}"
                    PaymentsTable.update({ PaymentsTable.id eq uuidFrom(paymentId) }) {
                        it[PaymentsTable.status] = PaymentStatus.AUTHORIZED.name
                        it[PaymentsTable.transactionId] = transactionId
                    }
                    PaymentConfirmResponse(
                        paymentId = paymentId,
                        status = PaymentStatus.AUTHORIZED,
                        paymentUrl = "https://payments.local/checkout/$paymentId",
                    )
                }
            }
        }
    }

    suspend fun paymentWebhook(request: PaymentWebhookRequest) = withContext(Dispatchers.IO) {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(request.paymentId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            val currentStatus = PaymentStatus.valueOf(row[PaymentsTable.status])
            if (currentStatus != PaymentStatus.AUTHORIZED) {
                throw ApiException(HttpStatusCode.Conflict, "INVALID_PAYMENT_STATUS", "Payment must be in AUTHORIZED status for webhook")
            }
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

    suspend fun refundPayment(paymentId: String): PaymentDto = withContext(Dispatchers.IO) {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            val currentStatus = PaymentStatus.valueOf(row[PaymentsTable.status])
            if (currentStatus != PaymentStatus.CAPTURED && currentStatus != PaymentStatus.AUTHORIZED) {
                throw ApiException(HttpStatusCode.Conflict, "INVALID_PAYMENT_STATUS", "Payment cannot be refunded in current status")
            }
            PaymentsTable.update({ PaymentsTable.id eq uuidFrom(paymentId) }) {
                it[PaymentsTable.status] = PaymentStatus.REFUNDED.name
            }
            PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.single().toPaymentDto()
        }
    }

    suspend fun markWebhookProcessed(webhookId: String): Boolean = withContext(Dispatchers.IO) {
        transaction {
            try {
                ProcessedWebhooksTable.insert {
                    it[ProcessedWebhooksTable.webhookId] = webhookId
                    it[ProcessedWebhooksTable.processedAt] = nowInstant()
                }
                true
            } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                false
            }
        }
    }

    suspend fun removeWebhookNonce(webhookId: String) = withContext(Dispatchers.IO) {
        transaction {
            ProcessedWebhooksTable.deleteWhere { ProcessedWebhooksTable.webhookId eq webhookId }
        }
    }

    suspend fun cleanupExpiredWebhooks(olderThanSeconds: Long): Int = withContext(Dispatchers.IO) {
        transaction {
            val cutoff = Instant.now().minusSeconds(olderThanSeconds)
            val expired = ProcessedWebhooksTable.selectAll()
                .where { ProcessedWebhooksTable.processedAt less cutoff }
                .map { it[ProcessedWebhooksTable.webhookId] }
            expired.forEach { id ->
                ProcessedWebhooksTable.deleteWhere { ProcessedWebhooksTable.webhookId eq id }
            }
            expired.size
        }
    }

    suspend fun getReviews(productId: String, page: Int, size: Int): PageResponse<ReviewDto> = withContext(Dispatchers.IO) {
        transaction {
            activeProduct(productId)
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            val query = ReviewsTable.selectAll().where { ReviewsTable.productId eq uuidFrom(productId) }
            val totalItems = query.count()
            val sorted = query.orderBy(ReviewsTable.createdAt to SortOrder.DESC)
                .limit(safeSize).offset((safePage * safeSize).toLong()).toList()
            val userIds = sorted.map { it[ReviewsTable.userId] }.distinct()
            val userNames = UsersTable.selectAll()
                .where { UsersTable.id inList userIds }
                .associate { it[UsersTable.id] to it[UsersTable.fullName] }
            val items = sorted.map { row ->
                ReviewDto(
                    id = row[ReviewsTable.id].toString(),
                    userId = row[ReviewsTable.userId].toString(),
                    authorName = userNames[row[ReviewsTable.userId]] ?: "Unknown",
                    productId = productId,
                    rating = row[ReviewsTable.rating],
                    text = row[ReviewsTable.text],
                    createdAt = row[ReviewsTable.createdAt].toString(),
                )
            }
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    suspend fun createReview(userId: String, productId: String, request: CreateReviewRequest): ReviewDto = withContext(Dispatchers.IO) {
        if (request.rating !in 1..5 || request.text.length > 2000) {
            throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Invalid review")
        }
        transaction {
            val productRow = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            if (!productRow[ProductsTable.isActive]) {
                throw ApiException(HttpStatusCode.BadRequest, "PRODUCT_INACTIVE", "Product is not available")
            }
            val existing = ReviewsTable.selectAll().where {
                (ReviewsTable.userId eq uuidFrom(userId)) and (ReviewsTable.productId eq uuidFrom(productId))
            }.singleOrNull()
            if (existing != null) {
                throw ApiException(HttpStatusCode.Conflict, "REVIEW_EXISTS", "Review already exists")
            }
            val hasCompletedOrder = (OrderItemsTable innerJoin OrdersTable)
                .select(OrderItemsTable.id)
                .where {
                    (OrdersTable.userId eq uuidFrom(userId)) and
                        (OrdersTable.status eq OrderStatus.COMPLETED.name) and
                        (OrderItemsTable.productId eq uuidFrom(productId))
                }
                .any()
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
                it[ReviewsTable.createdAt] = nowInstant()
            }
            recalculateRating(productId)
            val user = requireUser(userId)
            ReviewDto(reviewId, userId, user.fullName, productId, request.rating, request.text.trim(), now())
        }
    }

    suspend fun deleteReview(user: UserRecord, reviewId: String) = withContext(Dispatchers.IO) {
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
        val now = Instant.now()
        categoryTreeCache?.let { (exp, map) ->
            if (now.isBefore(exp)) return map[categoryId] ?: setOf(categoryId)
        }
        return synchronized(categoryTreeLock) {
            categoryTreeCache?.let { (exp, map) ->
                if (now.isBefore(exp)) return@synchronized map[categoryId] ?: setOf(categoryId)
            }
            val all = CategoriesTable.selectAll().map { it.toCategoryDto() }
            val descendants = all.associate { cat -> cat.id to computeDescendantSet(cat.id, all) }
            categoryTreeCache = now.plusSeconds(categoryTreeTtlSeconds) to descendants
            descendants[categoryId] ?: setOf(categoryId)
        }
    }

    private fun computeDescendantSet(rootId: String, all: List<CategoryDto>): Set<String> {
        val result = linkedSetOf(rootId)
        var changed = true
        while (changed) {
            changed = false
            all.filter { it.parentId in result && it.id !in result }.forEach {
                result += it.id
                changed = true
            }
        }
        return result
    }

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

    private fun recalculateRating(productId: String) {
        val productRow = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull() ?: return
        val avgRating = ReviewsTable.select(ReviewsTable.rating.avg())
            .where { ReviewsTable.productId eq uuidFrom(productId) }
            .single()[ReviewsTable.rating.avg()]?.toDouble()
        ProductsTable.update({ ProductsTable.id eq uuidFrom(productId) }) {
            it[ProductsTable.rating] = avgRating
        }
    }

    private fun requireUser(userId: String): UserRecord =
        UsersTable.selectAll().where { UsersTable.id eq uuidFrom(userId) }.singleOrNull()?.toUserRecord()
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "User not found")

    private fun requireConfiguredAuthBackend() {
        if (keycloak == null && !localAuthEnabled) {
            throw ApiException(
                HttpStatusCode.BadGateway,
                "KEYCLOAK_NOT_CONFIGURED",
                "Keycloak is required unless AUTH_BACKEND=local is set",
            )
        }
    }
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

private fun Iterable<org.jetbrains.exposed.sql.ResultRow>.toProductRecords(): List<ProductRecord> {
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
        createdAt = this[OrdersTable.createdAt].toString(),
        comment = this[OrdersTable.comment],
    )
}

private fun List<org.jetbrains.exposed.sql.ResultRow>.toOrderDtos(): List<OrderDto> {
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

private val trivialPasswords = setOf(
    "password", "12345678", "qwerty12", "admin123", "letmein1", "welcome1",
    "monkey12", "dragon12", "master12", "access12", "shadow12", "11111111",
    "sunshine", "princess", "football", "iloveyou", "trustno1", "123456789",
)

private fun validatePassword(password: String) {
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

private val avatarUrlRegex = Regex("^/uploads/[A-Za-z0-9._/\\-]+$")

private fun validateAvatarUrl(url: String) {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.length > 512)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "avatarUrl is required and must not exceed 512 characters")
    if (!avatarUrlRegex.matches(trimmed) || trimmed.contains("..") || trimmed.contains("\\"))
        throw ApiException(HttpStatusCode.BadRequest, "INVALID_AVATAR_URL", "avatarUrl must be a relative /uploads/... path")
}


