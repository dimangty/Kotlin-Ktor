package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import java.math.BigDecimal
import java.time.Instant
import kotlin.math.ceil

internal class ShopStore(
    private val stateStore: BackendStateStore,
) {
    private val lock = Any()
    private val users = linkedMapOf<String, UserRecord>()
    private val usersByEmail = linkedMapOf<String, String>()
    private val sessions = TokenService()
    private val keycloak = KeycloakAuthBackend.fromEnvironment()
    private val localAuthEnabled = authBackendMode() == "local"
    private val pins = linkedMapOf<String, DevicePinRecord>()
    private val carts = linkedMapOf<String, MutableMap<String, Int>>()
    private val addresses = linkedMapOf<String, AddressRecord>()
    private val orders = linkedMapOf<String, OrderRecord>()
    private val payments = linkedMapOf<String, PaymentRecord>()
    private val reviews = linkedMapOf<String, ReviewRecord>()
    private var nextOrderNumber = 1042

    private val categories = listOf(
        CategoryDto(electronicsId, "Электроника", null, "/icons/electronics.svg", 10),
        CategoryDto(homeId, "Дом", null, "/icons/home.svg", 20),
        CategoryDto(sportId, "Спорт", null, "/icons/sport.svg", 30),
        CategoryDto(kidsId, "Дети", null, "/icons/kids.svg", 40),
        CategoryDto(audioId, "Наушники", electronicsId, "/icons/headphones.svg", 10),
    )

    private val products = linkedMapOf(
        productHeadphonesId to ProductRecord(
            id = productHeadphonesId,
            categoryId = audioId,
            name = "Беспроводные наушники",
            description = "Шумоподавление, Bluetooth 5.3, USB-C и до 32 часов работы.",
            price = BigDecimal("4990"),
            discountPrice = null,
            stock = 18,
            rating = 4.7,
            imageUrls = listOf(productImageUrl("headphones.jpg")),
            isActive = true,
            soldLast30Days = 340,
        ),
        productBlenderId to ProductRecord(
            id = productBlenderId,
            categoryId = homeId,
            name = "Кухонный блендер",
            description = "Стеклянная чаша, 6 скоростей и режим колки льда.",
            price = BigDecimal("6490"),
            discountPrice = null,
            stock = 9,
            rating = 4.6,
            imageUrls = listOf(productImageUrl("blender.jpg")),
            isActive = true,
            soldLast30Days = 280,
        ),
        productWatchId to ProductRecord(
            id = productWatchId,
            categoryId = sportId,
            name = "Фитнес-браслет",
            description = "Пульс, сон, тренировки и защита от воды.",
            price = BigDecimal("3990"),
            discountPrice = BigDecimal("3490"),
            stock = 24,
            rating = 4.5,
            imageUrls = listOf(productImageUrl("watch.jpg")),
            isActive = true,
            soldLast30Days = 180,
        ),
        productBackpackId to ProductRecord(
            id = productBackpackId,
            categoryId = kidsId,
            name = "Детский рюкзак",
            description = "Легкий рюкзак с эргономичной спинкой.",
            price = BigDecimal("2490"),
            discountPrice = null,
            stock = 31,
            rating = 4.8,
            imageUrls = listOf(productImageUrl("backpack.jpg")),
            isActive = true,
            soldLast30Days = 155,
        ),
        productLampId to ProductRecord(
            id = productLampId,
            categoryId = homeId,
            name = "Настольная лампа",
            description = "Теплый и холодный свет, диммер и компактное основание.",
            price = BigDecimal("1990"),
            discountPrice = null,
            stock = 45,
            rating = 4.4,
            imageUrls = listOf(productImageUrl("lamp.jpg")),
            isActive = true,
            soldLast30Days = 121,
        ),
    )

    init {
        stateStore.load()?.let(::restore)
    }

    fun register(request: RegisterRequest): TokenResponse = locked {
        validateEmail(request.email)
        validatePhone(request.phone)
        validatePassword(request.password)
        requireConfiguredAuthBackend()
        val email = request.email.trim().lowercase()
        if (usersByEmail.containsKey(email)) {
            throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
        }
        val userId = uuid()
        val user = UserRecord(
            id = userId,
            email = email,
            passwordHash = Passwords.hash(request.password),
            fullName = request.fullName.trim(),
            phone = request.phone.trim(),
            avatarUrl = null,
            defaultAddressId = null,
            createdAt = now(),
            isAdmin = isAdminEmail(email),
        )
        val token = keycloak?.registerAndLogin(request, userId) ?: sessions.issue(userId).toResponse(userId)
        val storedUser = user.copy(id = token.userId)
        users[storedUser.id] = storedUser
        usersByEmail[email] = storedUser.id
        persist()
        token
    }

    fun login(request: LoginRequest): TokenResponse = locked {
        val user = userByEmail(request.email)
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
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
            users[principal.userId]?.let { return@locked it }
            principal.email
                ?.trim()
                ?.lowercase()
                ?.let(usersByEmail::get)
                ?.let { existingUserId ->
                    migrateUserId(existingUserId, principal.userId)
                    return@locked users.requireUser(principal.userId)
                }
            return@locked restoreUserFromPrincipal(principal)
        }
        requireConfiguredAuthBackend()
        val userId = sessions.userId(accessToken)
        users[userId] ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid token")
    }

    fun userDto(userId: String): UserDto = locked {
        users.requireUser(userId).toDto()
    }

    fun updateProfile(userId: String, request: UpdateProfileRequest): UserDto = locked {
        if (request.email != null) {
            throw ApiException(HttpStatusCode.BadRequest, "EMAIL_CHANGE_NOT_ALLOWED", "Email cannot be changed here")
        }
        val current = users.requireUser(userId)
        request.defaultAddressId?.let { addressId ->
            val address = addresses[addressId]
                ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
            if (address.userId != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "ADDRESS_FORBIDDEN", "Address belongs to another user")
            }
        }
        val updated = current.copy(
            fullName = request.fullName.trim(),
            phone = request.phone.trim(),
            defaultAddressId = request.defaultAddressId,
        )
        users[userId] = updated
        persist()
        updated.toDto()
    }

    fun updateAvatar(userId: String, avatarUrl: String): UserDto = locked {
        val user = users.requireUser(userId).copy(avatarUrl = avatarUrl.trim())
        users[userId] = user
        persist()
        user.toDto()
    }

    fun changePassword(userId: String, request: ChangePasswordRequest) = locked {
        validatePassword(request.newPassword)
        val user = users.requireUser(userId)
        if (!Passwords.verify(request.oldPassword, user.passwordHash)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        users[userId] = user.copy(passwordHash = Passwords.hash(request.newPassword))
        persist()
    }

    fun createPin(userId: String, request: PinSetRequest) = locked {
        validatePin(request.pin)
        val key = pinKey(userId, request.deviceId)
        if (pins.containsKey(key)) {
            throw ApiException(HttpStatusCode.Conflict, "PIN_ALREADY_SET", "PIN already set")
        }
        pins[key] = DevicePinRecord(
            userId = userId,
            deviceId = request.deviceId,
            deviceName = request.deviceName,
            pinHash = PinHashes.hash(request.pin),
            failedAttempts = 0,
            lockCount = 0,
            lockedUntil = null,
            createdAt = now(),
            lastUsedAt = now(),
        )
        persist()
    }

    fun loginByPin(request: PinLoginRequest): TokenResponse = locked {
        val record = pins.values.firstOrNull { it.deviceId == request.deviceId }
            ?: throw ApiException(HttpStatusCode.NotFound, "PIN_NOT_SET", "PIN is not set")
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
                    pins.remove(pinKey(record.userId, record.deviceId))
                    persist()
                    throw ApiException(HttpStatusCode.NotFound, "PIN_NOT_SET", "PIN has been removed")
                }
                val lockedUntil = Instant.now().plusSeconds(300).toString()
                pins[pinKey(record.userId, record.deviceId)] = record.copy(
                    failedAttempts = 0,
                    lockCount = lockCount,
                    lockedUntil = lockedUntil,
                )
                persist()
                throw ApiException(
                    HttpStatusCode(423, "Locked"),
                    "PIN_LOCKED",
                    "PIN is locked",
                    mapOf("lockedUntil" to lockedUntil),
                )
            }
            pins[pinKey(record.userId, record.deviceId)] = record.copy(failedAttempts = failedAttempts)
            persist()
            throw ApiException(
                HttpStatusCode.Unauthorized,
                "INVALID_PIN",
                "Invalid PIN",
                mapOf("attemptsLeft" to attemptsLeft.toString()),
            )
        }
        pins[pinKey(record.userId, record.deviceId)] = record.copy(
            failedAttempts = 0,
            lockCount = 0,
            lockedUntil = null,
            lastUsedAt = now(),
        )
        persist()
        keycloak?.tokenExchange(record.userId) ?: sessions.issue(record.userId).toResponse(record.userId)
    }

    fun changePin(userId: String, request: PinChangeRequest) = locked {
        validatePin(request.newPin)
        val key = pinKey(userId, request.deviceId)
        val record = pins[key] ?: throw ApiException(HttpStatusCode.NotFound, "PIN_NOT_SET", "PIN is not set")
        if (!PinHashes.verify(request.currentPin, record.pinHash)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "Invalid PIN")
        }
        pins[key] = record.copy(pinHash = PinHashes.hash(request.newPin), failedAttempts = 0, lockedUntil = null)
        persist()
    }

    fun deletePin(userId: String, deviceId: String) = locked {
        pins.remove(pinKey(userId, deviceId)) ?: throw ApiException(HttpStatusCode.NotFound, "PIN_NOT_SET", "PIN is not set")
        persist()
    }

    fun getPinDevices(userId: String): List<DevicePinDto> = locked {
        pins.values.filter { it.userId == userId }
            .map { DevicePinDto(it.deviceId, it.deviceName, it.createdAt, it.lastUsedAt, it.lockedUntil) }
    }

    fun getCategories(parentId: String?): List<CategoryDto> = locked {
        categories.filter { it.parentId == parentId }.sortedBy { it.sortOrder }
    }

    fun getCategory(id: String): CategoryDto = locked {
        categories.firstOrNull { it.id == id }
            ?: throw ApiException(HttpStatusCode.NotFound, "CATEGORY_NOT_FOUND", "Category not found")
    }

    fun getProduct(id: String): ProductDto = locked {
        products[id]?.takeIf { it.isActive }?.toDto()
            ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
    }

    fun listProducts(categoryId: String?, page: Int, size: Int, sort: String?): PageResponse<ProductSummaryDto> = locked {
        val categoryFilter = categoryId?.let(::categoryWithDescendants)
        val filtered = products.values
            .filter { it.isActive }
            .filter { categoryFilter == null || it.categoryId in categoryFilter }
        val sorted = when (sort) {
            "price_asc" -> filtered.sortedBy { it.salePrice() }
            "price_desc" -> filtered.sortedByDescending { it.salePrice() }
            "rating" -> filtered.sortedByDescending { it.rating }
            "new" -> filtered.asReversed()
            else -> filtered.sortedBy { it.name }
        }
        sorted.map { it.toSummaryDto() }.page(page, size)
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
        products.values
            .filter { it.isActive }
            .filter { normalized.isBlank() || it.name.lowercase().contains(normalized) || it.description.lowercase().contains(normalized) }
            .filter { categoryId == null || it.categoryId in categoryWithDescendants(categoryId) }
            .filter { priceMin == null || it.salePrice() >= priceMin }
            .filter { priceMax == null || it.salePrice() <= priceMax }
            .sortedByDescending { it.rating }
            .map { it.toSummaryDto() }
            .page(page, size)
    }

    fun popularProducts(limit: Int): List<ProductSummaryDto> = locked {
        products.values
            .filter { it.isActive }
            .sortedByDescending { it.soldLast30Days }
            .take(limit.coerceIn(1, 50))
            .map { it.toSummaryDto() }
    }

    fun patchStock(productId: String, delta: Int): ProductDto = locked {
        val product = products[productId] ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
        val nextStock = product.stock + delta
        if (nextStock < 0) {
            throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "Stock cannot be negative")
        }
        val updated = product.copy(stock = nextStock)
        products[productId] = updated
        persist()
        updated.toDto()
    }

    fun getCart(userId: String): CartDto = locked {
        buildCart(userId)
    }

    fun addCartItem(userId: String, request: AddCartItemRequest): CartDto = locked {
        if (request.quantity <= 0) {
            throw ApiException(HttpStatusCode.BadRequest, "INVALID_QUANTITY", "Quantity must be positive")
        }
        val product = activeProduct(request.productId)
        val cart = carts.getOrPut(userId) { linkedMapOf() }
        val nextQuantity = (cart[request.productId] ?: 0) + request.quantity
        if (nextQuantity > product.stock) {
            throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "Requested quantity exceeds stock")
        }
        cart[request.productId] = nextQuantity
        persist()
        buildCart(userId)
    }

    fun updateCartItem(userId: String, productId: String, request: UpdateCartItemRequest): CartDto = locked {
        val product = activeProduct(productId)
        val cart = carts.getOrPut(userId) { linkedMapOf() }
        if (request.quantity <= 0) {
            cart.remove(productId)
        } else {
            if (request.quantity > product.stock) {
                throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "Requested quantity exceeds stock")
            }
            cart[productId] = request.quantity
        }
        persist()
        buildCart(userId)
    }

    fun removeCartItem(userId: String, productId: String): CartDto = locked {
        carts.getOrPut(userId) { linkedMapOf() }.remove(productId)
        persist()
        buildCart(userId)
    }

    fun clearCart(userId: String) = locked {
        carts.remove(userId)
        persist()
    }

    fun createOrder(userId: String, request: CreateOrderRequest): OrderDto = locked {
        val cart = carts[userId].orEmpty()
        if (cart.isEmpty()) {
            throw ApiException(HttpStatusCode.BadRequest, "CART_IS_EMPTY", "Cart is empty")
        }
        val address = addresses[request.deliveryAddressId]
            ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
        if (address.userId != userId) {
            throw ApiException(HttpStatusCode.Forbidden, "ADDRESS_FORBIDDEN", "Address belongs to another user")
        }

        val orderItems = cart.map { (productId, quantity) ->
            val product = activeProduct(productId)
            OrderItemDto(product.id, product.name, quantity, product.salePrice())
        }
        val outOfStock = orderItems.filter { item -> item.quantity > products.getValue(item.productId).stock }
        if (outOfStock.isNotEmpty()) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "OUT_OF_STOCK",
                "Some items are out of stock: ${outOfStock.joinToString { it.productName }}",
                mapOf("items" to outOfStock.joinToString(",") { it.productId }),
            )
        }
        orderItems.forEach { item ->
            val product = products.getValue(item.productId)
            products[item.productId] = product.copy(stock = product.stock - item.quantity)
        }

        val orderId = uuid()
        val paymentId = uuid()
        val total = orderItems.fold(BigDecimal.ZERO) { sum, item -> sum + item.priceSnapshot * item.quantity.toBigDecimal() }
        val order = OrderRecord(
            id = orderId,
            number = nextOrderNumber++,
            userId = userId,
            status = OrderStatus.CREATED,
            items = orderItems,
            totalAmount = total,
            deliveryAddressId = address.id,
            paymentId = paymentId,
            createdAt = now(),
            comment = request.comment,
        )
        val payment = PaymentRecord(
            id = paymentId,
            orderId = orderId,
            userId = userId,
            method = request.paymentMethod,
            status = PaymentStatus.PENDING,
            amount = total,
            transactionId = null,
        )
        orders[orderId] = order
        payments[paymentId] = payment
        carts.remove(userId)
        persist()
        order.toDto()
    }

    fun listOrders(userId: String, page: Int, size: Int, status: String?): PageResponse<OrderDto> = locked {
        val statusFilter = status?.let { runCatching { OrderStatus.valueOf(it) }.getOrNull() }
        orders.values
            .filter { it.userId == userId }
            .filter { statusFilter == null || it.status == statusFilter }
            .sortedByDescending { it.createdAt }
            .map { it.toDto() }
            .page(page, size)
    }

    fun getOrder(userId: String, orderId: String): OrderDto = locked {
        val order = orders[orderId] ?: throw ApiException(HttpStatusCode.NotFound, "ORDER_NOT_FOUND", "Order not found")
        if (order.userId != userId) {
            throw ApiException(HttpStatusCode.Forbidden, "ORDER_FORBIDDEN", "Order belongs to another user")
        }
        order.toDto()
    }

    fun cancelOrder(userId: String, orderId: String): OrderDto = locked {
        val order = orders[orderId] ?: throw ApiException(HttpStatusCode.NotFound, "ORDER_NOT_FOUND", "Order not found")
        if (order.userId != userId) {
            throw ApiException(HttpStatusCode.Forbidden, "ORDER_FORBIDDEN", "Order belongs to another user")
        }
        if (order.status != OrderStatus.CREATED && order.status != OrderStatus.PAID) {
            throw ApiException(HttpStatusCode.Conflict, "CANCEL_NOT_ALLOWED", "Order cannot be cancelled")
        }
        order.items.forEach { item ->
            val product = products.getValue(item.productId)
            products[item.productId] = product.copy(stock = product.stock + item.quantity)
        }
        val updated = order.copy(status = OrderStatus.CANCELLED)
        orders[order.id] = updated
        order.paymentId?.let { paymentId ->
            payments[paymentId]?.let { payment ->
                payments[paymentId] = payment.copy(status = PaymentStatus.REFUNDED)
            }
        }
        persist()
        updated.toDto()
    }

    fun getAddresses(userId: String): List<AddressDto> = locked {
        addresses.values.filter { it.userId == userId }.map { it.toDto() }
    }

    fun createAddress(userId: String, request: UpsertAddressRequest): AddressDto = locked {
        val address = AddressRecord(
            id = uuid(),
            userId = userId,
            city = request.city.trim(),
            street = request.street.trim(),
            house = request.house.trim(),
            apartment = request.apartment.trim(),
            comment = request.comment?.trim(),
        )
        addresses[address.id] = address
        val user = users.requireUser(userId)
        if (user.defaultAddressId == null) {
            users[userId] = user.copy(defaultAddressId = address.id)
        }
        persist()
        address.toDto()
    }

    fun updateAddress(userId: String, addressId: String, request: UpsertAddressRequest): AddressDto = locked {
        val current = addresses[addressId] ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
        if (current.userId != userId) {
            throw ApiException(HttpStatusCode.Forbidden, "ADDRESS_FORBIDDEN", "Address belongs to another user")
        }
        val updated = current.copy(
            city = request.city.trim(),
            street = request.street.trim(),
            house = request.house.trim(),
            apartment = request.apartment.trim(),
            comment = request.comment?.trim(),
        )
        addresses[addressId] = updated
        persist()
        updated.toDto()
    }

    fun deleteAddress(userId: String, addressId: String) = locked {
        val address = addresses[addressId] ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
        if (address.userId != userId) {
            throw ApiException(HttpStatusCode.Forbidden, "ADDRESS_FORBIDDEN", "Address belongs to another user")
        }
        val isInActiveOrder = orders.values.any {
            it.deliveryAddressId == addressId && it.status != OrderStatus.CANCELLED && it.status != OrderStatus.COMPLETED
        }
        if (isInActiveOrder) {
            throw ApiException(HttpStatusCode.Conflict, "ADDRESS_IN_USE", "Address is used by active order")
        }
        addresses.remove(addressId)
        val user = users.requireUser(userId)
        if (user.defaultAddressId == addressId) {
            users[userId] = user.copy(defaultAddressId = null)
        }
        persist()
    }

    fun getPayment(userId: String, paymentId: String): PaymentDto = locked {
        val payment = payments[paymentId] ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
        if (payment.userId != userId) {
            throw ApiException(HttpStatusCode.Forbidden, "PAYMENT_FORBIDDEN", "Payment belongs to another user")
        }
        payment.toDto()
    }

    fun confirmPayment(userId: String, paymentId: String): PaymentConfirmResponse = locked {
        val payment = payments[paymentId] ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
        if (payment.userId != userId) {
            throw ApiException(HttpStatusCode.Forbidden, "PAYMENT_FORBIDDEN", "Payment belongs to another user")
        }
        val updated = if (payment.method == PaymentMethod.ON_DELIVERY) {
            payment.copy(status = PaymentStatus.AUTHORIZED, transactionId = "cash-${uuid()}")
        } else {
            payment.copy(status = PaymentStatus.AUTHORIZED, transactionId = "pay-${uuid()}")
        }
        payments[paymentId] = updated
        // Заказ переводится в PAID только после подтверждённого списания (webhook CAPTURED),
        // здесь оплата лишь инициируется.
        persist()
        PaymentConfirmResponse(
            paymentId = paymentId,
            status = updated.status,
            paymentUrl = if (payment.method == PaymentMethod.ON_DELIVERY) null else "https://payments.local/checkout/$paymentId",
        )
    }

    fun paymentWebhook(request: PaymentWebhookRequest) = locked {
        val payment = payments[request.paymentId] ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
        val nextStatus = when (request.status) {
            PaymentWebhookStatus.CAPTURED -> PaymentStatus.CAPTURED
            PaymentWebhookStatus.FAILED -> PaymentStatus.FAILED
        }
        payments[payment.id] = payment.copy(status = nextStatus, transactionId = request.transactionId ?: payment.transactionId)
        val order = orders.getValue(payment.orderId)
        orders[order.id] = order.copy(status = if (nextStatus == PaymentStatus.CAPTURED) OrderStatus.PAID else order.status)
        persist()
    }

    fun refundPayment(paymentId: String): PaymentDto = locked {
        val payment = payments[paymentId] ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
        val updated = payment.copy(status = PaymentStatus.REFUNDED)
        payments[paymentId] = updated
        persist()
        updated.toDto()
    }

    fun getReviews(productId: String, page: Int, size: Int): PageResponse<ReviewDto> = locked {
        activeProduct(productId)
        reviews.values
            .filter { it.productId == productId }
            .sortedByDescending { it.createdAt }
            .map { it.toDto(users[it.userId]?.fullName ?: "User") }
            .page(page, size)
    }

    fun createReview(userId: String, productId: String, request: CreateReviewRequest): ReviewDto = locked {
        activeProduct(productId)
        if (request.rating !in 1..5 || request.text.length > 2000) {
            throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Invalid review")
        }
        if (reviews.values.any { it.userId == userId && it.productId == productId }) {
            throw ApiException(HttpStatusCode.Conflict, "REVIEW_EXISTS", "Review already exists")
        }
        val hasCompletedOrder = orders.values.any { order ->
            order.userId == userId && order.status == OrderStatus.COMPLETED && order.items.any { it.productId == productId }
        }
        if (!hasCompletedOrder) {
            throw ApiException(HttpStatusCode.Forbidden, "PURCHASE_REQUIRED", "Completed purchase is required")
        }
        val review = ReviewRecord(uuid(), userId, productId, request.rating, request.text.trim(), now())
        reviews[review.id] = review
        recalculateRating(productId)
        persist()
        review.toDto(users.requireUser(userId).fullName)
    }

    fun deleteReview(user: UserRecord, reviewId: String) = locked {
        val review = reviews[reviewId] ?: throw ApiException(HttpStatusCode.NotFound, "REVIEW_NOT_FOUND", "Review not found")
        if (review.userId != user.id && !user.isAdmin) {
            throw ApiException(HttpStatusCode.Forbidden, "REVIEW_FORBIDDEN", "Review belongs to another user")
        }
        reviews.remove(reviewId)
        recalculateRating(review.productId)
        persist()
    }

    private fun activeProduct(productId: String): ProductRecord {
        val product = products[productId]
            ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
        if (!product.isActive) {
            throw ApiException(HttpStatusCode.BadRequest, "PRODUCT_INACTIVE", "Product is not available")
        }
        return product
    }

    private fun categoryWithDescendants(categoryId: String): Set<String> {
        val result = linkedSetOf(categoryId)
        var changed = true
        while (changed) {
            changed = false
            categories.filter { it.parentId in result && it.id !in result }.forEach {
                result += it.id
                changed = true
            }
        }
        return result
    }

    private fun buildCart(userId: String): CartDto {
        val items = carts[userId].orEmpty().map { (productId, quantity) ->
            val product = activeProduct(productId)
            CartItemDto(productId, product.name, quantity, product.salePrice(), product.imageUrls.firstOrNull())
        }
        val total = items.fold(BigDecimal.ZERO) { sum, item -> sum + item.priceSnapshot * item.quantity.toBigDecimal() }
        return CartDto(id = userId, userId = userId, items = items, totalAmount = total, updatedAt = now())
    }

    private fun recalculateRating(productId: String) {
        val product = products[productId] ?: return
        val productReviews = reviews.values.filter { it.productId == productId }
        val rating = if (productReviews.isEmpty()) 0.0 else productReviews.map { it.rating }.average()
        products[productId] = product.copy(rating = rating)
    }

    private fun restore(snapshot: ShopStoreSnapshot) {
        users.clear()
        users.putAll(snapshot.users)
        usersByEmail.clear()
        usersByEmail.putAll(snapshot.usersByEmail)
        pins.clear()
        pins.putAll(snapshot.pins)
        carts.clear()
        snapshot.carts.forEach { (userId, cart) -> carts[userId] = cart.toMutableMap() }
        addresses.clear()
        addresses.putAll(snapshot.addresses)
        orders.clear()
        orders.putAll(snapshot.orders)
        payments.clear()
        payments.putAll(snapshot.payments)
        reviews.clear()
        reviews.putAll(snapshot.reviews)
        products.clear()
        products.putAll(snapshot.products.mapValues { (_, product) -> product.withNormalizedImageUrls() })
        nextOrderNumber = snapshot.nextOrderNumber
    }

    private fun persist() {
        stateStore.save(
            ShopStoreSnapshot(
                users = users,
                usersByEmail = usersByEmail,
                pins = pins,
                carts = carts.mapValues { it.value.toMap() },
                addresses = addresses,
                orders = orders,
                payments = payments,
                reviews = reviews,
                products = products,
                nextOrderNumber = nextOrderNumber,
            ),
        )
    }

    private fun userByEmail(email: String): UserRecord? =
        usersByEmail[email.trim().lowercase()]?.let { users[it] }

    private fun migrateUserId(fromUserId: String, toUserId: String) {
        if (fromUserId == toUserId) return
        val user = users.remove(fromUserId)
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Unknown token subject")
        users[toUserId]?.let {
            throw ApiException(HttpStatusCode.Conflict, "USER_ID_CONFLICT", "User id already exists")
        }
        users[toUserId] = user.copy(id = toUserId)
        usersByEmail[user.email] = toUserId

        carts.remove(fromUserId)?.let { carts[toUserId] = it }

        pins.entries
            .filter { it.value.userId == fromUserId }
            .map { it.key to it.value }
            .forEach { (key, pin) ->
                pins.remove(key)
                pins[pinKey(toUserId, pin.deviceId)] = pin.copy(userId = toUserId)
            }

        addresses.entries
            .filter { it.value.userId == fromUserId }
            .forEach { (id, address) -> addresses[id] = address.copy(userId = toUserId) }

        orders.entries
            .filter { it.value.userId == fromUserId }
            .forEach { (id, order) -> orders[id] = order.copy(userId = toUserId) }

        payments.entries
            .filter { it.value.userId == fromUserId }
            .forEach { (id, payment) -> payments[id] = payment.copy(userId = toUserId) }

        reviews.entries
            .filter { it.value.userId == fromUserId }
            .forEach { (id, review) -> reviews[id] = review.copy(userId = toUserId) }

        persist()
    }

    private fun restoreUserFromPrincipal(principal: AuthenticatedPrincipal): UserRecord {
        val email = principal.email?.trim()?.lowercase()
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token email is missing")
        val user = UserRecord(
            id = principal.userId,
            email = email,
            passwordHash = "",
            fullName = principal.fullName.trim(),
            phone = "",
            avatarUrl = null,
            defaultAddressId = null,
            createdAt = now(),
            isAdmin = isAdminEmail(email),
        )
        users[user.id] = user
        usersByEmail[email] = user.id
        persist()
        return user
    }

    private fun requireConfiguredAuthBackend() {
        if (keycloak == null && !localAuthEnabled) {
            throw ApiException(
                HttpStatusCode.BadGateway,
                "KEYCLOAK_NOT_CONFIGURED",
                "Keycloak is required unless AUTH_BACKEND=local is set",
            )
        }
    }

    private fun <T> locked(block: () -> T): T = synchronized(lock) { block() }

    companion object {
        private const val electronicsId = "11111111-1111-1111-1111-111111111111"
        private const val homeId = "22222222-2222-2222-2222-222222222222"
        private const val sportId = "33333333-3333-3333-3333-333333333333"
        private const val kidsId = "44444444-4444-4444-4444-444444444444"
        private const val audioId = "55555555-5555-5555-5555-555555555555"
        private const val productHeadphonesId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
        private const val productBlenderId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa2"
        private const val productWatchId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa3"
        private const val productBackpackId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa4"
        private const val productLampId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa5"
    }
}

private fun MutableMap<String, UserRecord>.requireUser(userId: String): UserRecord =
    this[userId] ?: throw ApiException(HttpStatusCode.NotFound, "USER_NOT_FOUND", "User not found")

// Список email администраторов задаётся конфигурацией (env ADMIN_EMAILS или system property
// shopkmp.admin.emails), а не порядком регистрации — иначе первый зарегистрированный
// пользователь молча получал бы права администратора.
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
    if (!email.contains("@") || !email.contains(".")) {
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

private fun ProductRecord.withNormalizedImageUrls(): ProductRecord =
    copy(imageUrls = imageUrls.map(::normalizeProductImageUrl))

private fun normalizeProductImageUrl(url: String): String {
    val fileName = url.substringBefore('?').substringAfterLast('/').takeIf { it.isNotBlank() } ?: "mock.png"
    return productImageUrl(fileName)
}

private fun productImageUrl(fileName: String): String {
    val publicBaseUrl = (System.getProperty("shopkmp.public.base.url") ?: System.getenv("PUBLIC_BASE_URL") ?: "http://127.0.0.1:8080")
        .trim()
        .trimEnd('/')
    return "$publicBaseUrl/images/products/$fileName"
}

private fun <T> List<T>.page(page: Int, size: Int): PageResponse<T> {
    val safePage = page.coerceAtLeast(0)
    val safeSize = size.coerceIn(1, 100)
    val from = (safePage * safeSize).coerceAtMost(this.size)
    val to = (from + safeSize).coerceAtMost(this.size)
    val totalPages = if (isEmpty()) 0 else ceil(this.size.toDouble() / safeSize).toInt()
    return PageResponse(subList(from, to), safePage, safeSize, totalPages, this.size)
}

private fun pinKey(userId: String, deviceId: String): String = "$userId:$deviceId"
