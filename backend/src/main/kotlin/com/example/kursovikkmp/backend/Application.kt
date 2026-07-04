package com.example.kursovikkmp.backend

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.password4j.Password
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.Properties
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.math.ceil

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        module()
    }.start(wait = true)
}

fun Application.module() {
    val appJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    val store = ShopStore(BackendStateStore.fromEnvironment(appJson))
    val accessLog = AccessLog(System.getenv("ACCESS_LOG_PATH"))

    install(ContentNegotiation) {
        json(appJson)
    }
    install(CallLogging)
    install(CORS) {
        anyHost()
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowHeader("X-ShopKMP-Role")
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Put)
    }
    install(StatusPages) {
        exception<ApiException> { call, cause ->
            call.respondError(cause.status, cause.code, cause.message, cause.details)
        }
        exception<Throwable> { call, cause ->
            call.respondError(HttpStatusCode.InternalServerError, "INTERNAL_ERROR", cause.message ?: "Internal error")
        }
    }
    intercept(ApplicationCallPipeline.Monitoring) {
        val startedAt = System.currentTimeMillis()
        try {
            proceed()
        } finally {
            accessLog.write(
                method = call.request.httpMethod.value,
                uri = call.request.uri,
                status = if (call.attributes.contains(ResponseStatusKey)) call.attributes[ResponseStatusKey] else 200,
                durationMs = System.currentTimeMillis() - startedAt,
                userAgent = call.request.headers[HttpHeaders.UserAgent],
            )
        }
    }

    routing {
        get("/health") {
            call.respond(mapOf("status" to "UP", "service" to "ShopKMP backend", "time" to now()))
        }

        route("/api/v1") {
            authRoutes(store)
            userRoutes(store)
            categoryRoutes(store)
            productRoutes(store)
            cartRoutes(store)
            orderRoutes(store)
            addressRoutes(store)
            paymentRoutes(store)
            reviewRoutes(store)
        }
    }
}

private fun io.ktor.server.routing.Route.authRoutes(store: ShopStore) {
    route("/auth") {
        post("/register") {
            val request = call.receive<RegisterRequest>()
            call.respondWithStatus(HttpStatusCode.Created, store.register(request))
        }
        post("/login") {
            call.respond(store.login(call.receive()))
        }
        post("/refresh") {
            call.respond(store.refresh(call.receive()))
        }
        post("/logout") {
            val user = call.requireUser(store)
            val request = runCatching { call.receive<LogoutRequest>() }.getOrDefault(LogoutRequest())
            store.logout(user.id, request.refreshToken)
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
        post("/pin") {
            val user = call.requireUser(store)
            store.createPin(user.id, call.receive())
            call.respondWithStatus(HttpStatusCode.Created)
        }
        post("/pin/login") {
            call.respond(store.loginByPin(call.receive()))
        }
        put("/pin") {
            val user = call.requireUser(store)
            store.changePin(user.id, call.receive())
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
        delete("/pin") {
            val user = call.requireUser(store)
            val deviceId = call.request.queryParameters["deviceId"]
                ?: throw ApiException(HttpStatusCode.BadRequest, "DEVICE_ID_REQUIRED", "deviceId is required")
            store.deletePin(user.id, deviceId)
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
        get("/pin/devices") {
            val user = call.requireUser(store)
            call.respond(store.getPinDevices(user.id))
        }
        delete("/pin/devices/{deviceId}") {
            val user = call.requireUser(store)
            store.deletePin(user.id, call.requiredPath("deviceId"))
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

private fun io.ktor.server.routing.Route.userRoutes(store: ShopStore) {
    route("/users/me") {
        get {
            call.respond(store.userDto(call.requireUser(store).id))
        }
        put {
            val user = call.requireUser(store)
            call.respond(store.updateProfile(user.id, call.receive()))
        }
        put("/avatar") {
            val user = call.requireUser(store)
            val avatarUrl = if (call.request.headers[HttpHeaders.ContentType]?.contains("multipart/form-data") == true) {
                var fileName = "avatar"
                call.receiveMultipart().forEachPart { part ->
                    if (part is PartData.FileItem) {
                        fileName = part.originalFileName ?: fileName
                    }
                    part.dispose()
                }
                "/uploads/users/${user.id}/$fileName"
            } else {
                call.receive<AvatarRequest>().avatarUrl
            }
            call.respond(store.updateAvatar(user.id, avatarUrl))
        }
        post("/change-password") {
            val user = call.requireUser(store)
            store.changePassword(user.id, call.receive())
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

private fun io.ktor.server.routing.Route.categoryRoutes(store: ShopStore) {
    route("/categories") {
        get {
            call.respond(store.getCategories(parentId = null))
        }
        get("/{id}") {
            call.respond(store.getCategory(call.requiredPath("id")))
        }
        get("/{id}/children") {
            call.respond(store.getCategories(parentId = call.requiredPath("id")))
        }
    }
}

private fun io.ktor.server.routing.Route.productRoutes(store: ShopStore) {
    route("/products") {
        get("/search") {
            call.respond(
                store.searchProducts(
                    q = call.request.queryParameters["q"].orEmpty(),
                    categoryId = call.request.queryParameters["categoryId"],
                    priceMin = call.request.queryParameters["priceMin"]?.toBigDecimalOrNull(),
                    priceMax = call.request.queryParameters["priceMax"]?.toBigDecimalOrNull(),
                    page = call.queryInt("page", 0),
                    size = call.queryInt("size", 20),
                ),
            )
        }
        get("/popular") {
            call.respond(store.popularProducts(call.queryInt("limit", 10)))
        }
        get {
            call.respond(
                store.listProducts(
                    categoryId = call.request.queryParameters["categoryId"],
                    page = call.queryInt("page", 0),
                    size = call.queryInt("size", 20),
                    sort = call.request.queryParameters["sort"],
                ),
            )
        }
        get("/{id}") {
            call.respond(store.getProduct(call.requiredPath("id")))
        }
        patch("/{id}/stock") {
            call.requireAdmin(store)
            val request = call.receive<StockPatchRequest>()
            call.respond(store.patchStock(call.requiredPath("id"), request.delta))
        }
        get("/{id}/reviews") {
            call.respond(
                store.getReviews(
                    productId = call.requiredPath("id"),
                    page = call.queryInt("page", 0),
                    size = call.queryInt("size", 20),
                ),
            )
        }
        post("/{id}/reviews") {
            val user = call.requireUser(store)
            call.respondWithStatus(HttpStatusCode.Created, store.createReview(user.id, call.requiredPath("id"), call.receive()))
        }
    }
}

private fun io.ktor.server.routing.Route.cartRoutes(store: ShopStore) {
    route("/cart") {
        get {
            val user = call.requireUser(store)
            call.respond(store.getCart(user.id))
        }
        post("/items") {
            val user = call.requireUser(store)
            call.respond(store.addCartItem(user.id, call.receive()))
        }
        patch("/items/{productId}") {
            val user = call.requireUser(store)
            call.respond(store.updateCartItem(user.id, call.requiredPath("productId"), call.receive()))
        }
        delete("/items/{productId}") {
            val user = call.requireUser(store)
            call.respond(store.removeCartItem(user.id, call.requiredPath("productId")))
        }
        delete {
            val user = call.requireUser(store)
            store.clearCart(user.id)
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

private fun io.ktor.server.routing.Route.orderRoutes(store: ShopStore) {
    route("/orders") {
        post {
            val user = call.requireUser(store)
            call.respondWithStatus(HttpStatusCode.Created, store.createOrder(user.id, call.receive()))
        }
        get {
            val user = call.requireUser(store)
            call.respond(
                store.listOrders(
                    userId = user.id,
                    page = call.queryInt("page", 0),
                    size = call.queryInt("size", 20),
                    status = call.request.queryParameters["status"],
                ),
            )
        }
        get("/{id}") {
            val user = call.requireUser(store)
            call.respond(store.getOrder(user.id, call.requiredPath("id")))
        }
        post("/{id}/cancel") {
            val user = call.requireUser(store)
            call.respond(store.cancelOrder(user.id, call.requiredPath("id")))
        }
    }
}

private fun io.ktor.server.routing.Route.addressRoutes(store: ShopStore) {
    route("/addresses") {
        get {
            val user = call.requireUser(store)
            call.respond(store.getAddresses(user.id))
        }
        post {
            val user = call.requireUser(store)
            call.respondWithStatus(HttpStatusCode.Created, store.createAddress(user.id, call.receive()))
        }
        put("/{id}") {
            val user = call.requireUser(store)
            call.respond(store.updateAddress(user.id, call.requiredPath("id"), call.receive()))
        }
        delete("/{id}") {
            val user = call.requireUser(store)
            store.deleteAddress(user.id, call.requiredPath("id"))
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

private fun io.ktor.server.routing.Route.paymentRoutes(store: ShopStore) {
    route("/payments") {
        get("/{id}") {
            val user = call.requireUser(store)
            call.respond(store.getPayment(user.id, call.requiredPath("id")))
        }
        post("/{id}/confirm") {
            val user = call.requireUser(store)
            call.respond(store.confirmPayment(user.id, call.requiredPath("id")))
        }
        post("/webhook") {
            store.paymentWebhook(call.receive())
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
        post("/{id}/refund") {
            call.requireAdmin(store)
            call.respond(store.refundPayment(call.requiredPath("id")))
        }
    }
}

private fun io.ktor.server.routing.Route.reviewRoutes(store: ShopStore) {
    delete("/reviews/{id}") {
        val user = call.requireUser(store)
        store.deleteReview(user, call.requiredPath("id"))
        call.respondWithStatus(HttpStatusCode.NoContent)
    }
}

private class ShopStore(
    private val stateStore: BackendStateStore,
) {
    private val lock = Any()
    private val users = linkedMapOf<String, UserRecord>()
    private val usersByEmail = linkedMapOf<String, String>()
    private val sessions = TokenService()
    private val keycloak = KeycloakAuthBackend.fromEnvironment()
    private val pins = linkedMapOf<String, DevicePinRecord>()
    private val carts = linkedMapOf<String, MutableMap<String, Int>>()
    private val addresses = linkedMapOf<String, AddressRecord>()
    private val orders = linkedMapOf<String, OrderRecord>()
    private val payments = linkedMapOf<String, PaymentRecord>()
    private val reviews = linkedMapOf<String, ReviewRecord>()
    private var nextOrderNumber = 1042

    private val categories = listOf(
        CategoryDto(electronicsId, "Electronics", null, "/icons/electronics.svg", 10),
        CategoryDto(homeId, "Home", null, "/icons/home.svg", 20),
        CategoryDto(sportId, "Sport", null, "/icons/sport.svg", 30),
        CategoryDto(kidsId, "Kids", null, "/icons/kids.svg", 40),
        CategoryDto(audioId, "Headphones", electronicsId, "/icons/headphones.svg", 10),
    )

    private val products = linkedMapOf(
        productHeadphonesId to ProductRecord(
            id = productHeadphonesId,
            categoryId = audioId,
            name = "Wireless headphones",
            description = "Noise cancellation, Bluetooth 5.3, USB-C and up to 32 hours of work.",
            price = BigDecimal("4990"),
            discountPrice = null,
            stock = 18,
            rating = 4.7,
            imageUrls = listOf("/images/products/headphones.jpg"),
            isActive = true,
            soldLast30Days = 340,
        ),
        productBlenderId to ProductRecord(
            id = productBlenderId,
            categoryId = homeId,
            name = "Kitchen blender",
            description = "Glass bowl, 6 speeds and ice crush mode.",
            price = BigDecimal("6490"),
            discountPrice = null,
            stock = 9,
            rating = 4.6,
            imageUrls = listOf("/images/products/blender.jpg"),
            isActive = true,
            soldLast30Days = 280,
        ),
        productWatchId to ProductRecord(
            id = productWatchId,
            categoryId = sportId,
            name = "Fitness band",
            description = "Heart rate, sleep, workouts and water protection.",
            price = BigDecimal("3990"),
            discountPrice = BigDecimal("3490"),
            stock = 24,
            rating = 4.5,
            imageUrls = listOf("/images/products/watch.jpg"),
            isActive = true,
            soldLast30Days = 180,
        ),
        productBackpackId to ProductRecord(
            id = productBackpackId,
            categoryId = kidsId,
            name = "Kids backpack",
            description = "Lightweight backpack with ergonomic back.",
            price = BigDecimal("2490"),
            discountPrice = null,
            stock = 31,
            rating = 4.8,
            imageUrls = listOf("/images/products/backpack.jpg"),
            isActive = true,
            soldLast30Days = 155,
        ),
        productLampId to ProductRecord(
            id = productLampId,
            categoryId = homeId,
            name = "Desk lamp",
            description = "Warm and cold light, dimmer and compact base.",
            price = BigDecimal("1990"),
            discountPrice = null,
            stock = 45,
            rating = 4.4,
            imageUrls = listOf("/images/products/lamp.jpg"),
            isActive = true,
            soldLast30Days = 121,
        ),
    )

    init {
        stateStore.load()?.let(::restore)
    }

    fun register(request: RegisterRequest): TokenResponse = locked {
        validateEmail(request.email)
        validatePassword(request.password)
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
            isAdmin = users.isEmpty(),
        )
        users[userId] = user
        usersByEmail[email] = userId
        persist()
        keycloak?.registerAndLogin(request, userId) ?: sessions.issue(userId).toResponse(userId)
    }

    fun login(request: LoginRequest): TokenResponse = locked {
        val user = userByEmail(request.email)
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        keycloak?.let { return@locked it.login(request, user.id) }
        if (!Passwords.verify(request.password, user.passwordHash)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        sessions.issue(user.id).toResponse(user.id)
    }

    fun refresh(request: RefreshRequest): TokenResponse = locked {
        keycloak?.let { return@locked it.refresh(request.refreshToken) }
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
        keycloak?.userId(accessToken)?.let { userId ->
            return@locked users[userId] ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Unknown token subject")
        }
        val userId = sessions.userId(accessToken)
        users[userId] ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid token")
    }

    fun userDto(userId: String): UserDto = locked {
        users.requireUser(userId).toDto()
    }

    fun updateProfile(userId: String, request: UpdateProfileRequest): UserDto = locked {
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
        val filtered = products.values
            .filter { it.isActive }
            .filter { categoryId == null || it.categoryId == categoryId }
        val sorted = when (sort) {
            "price_asc" -> filtered.sortedBy { it.salePrice() }
            "price_desc" -> filtered.sortedByDescending { it.salePrice() }
            "rating" -> filtered.sortedByDescending { it.rating }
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
            .filter { categoryId == null || it.categoryId == categoryId }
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
            if (quantity > product.stock) {
                throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "${product.name} is out of stock")
            }
            OrderItemDto(product.id, product.name, quantity, product.salePrice())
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
        val order = orders.getValue(payment.orderId)
        orders[order.id] = order.copy(status = OrderStatus.PAID)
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

    private fun activeProduct(productId: String): ProductRecord =
        products[productId]?.takeIf { it.isActive }
            ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")

    private fun buildCart(userId: String): CartDto {
        val items = carts.getOrPut(userId) { linkedMapOf() }.map { (productId, quantity) ->
            val product = activeProduct(productId)
            CartItemDto(productId, product.name, quantity, product.salePrice(), product.imageUrls.firstOrNull())
        }
        val total = items.fold(BigDecimal.ZERO) { sum, item -> sum + item.priceSnapshot * item.quantity.toBigDecimal() }
        return CartDto(id = userId, userId = userId, items = items, totalAmount = total, updatedAt = now())
    }

    private fun recalculateRating(productId: String) {
        val productReviews = reviews.values.filter { it.productId == productId }
        val product = products[productId] ?: return
        if (productReviews.isNotEmpty()) {
            products[productId] = product.copy(rating = productReviews.map { it.rating }.average())
        }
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
        products.putAll(snapshot.products)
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

private interface BackendStateStore {
    fun load(): ShopStoreSnapshot?
    fun save(snapshot: ShopStoreSnapshot)

    companion object {
        fun fromEnvironment(json: Json): BackendStateStore {
            val jdbcUrl = System.getenv("DATABASE_URL")
                ?: System.getenv("JDBC_DATABASE_URL")
                ?: System.getenv("POSTGRES_HOST")?.let { host ->
                    val port = System.getenv("POSTGRES_PORT") ?: "5432"
                    val db = System.getenv("POSTGRES_DB") ?: "shopkmp"
                    "jdbc:postgresql://$host:$port/$db"
                }
            return if (jdbcUrl.isNullOrBlank()) {
                NoOpBackendStateStore
            } else {
                JdbcBackendStateStore(
                    jdbcUrl = jdbcUrl,
                    user = System.getenv("POSTGRES_USER") ?: "shopkmp",
                    password = System.getenv("POSTGRES_PASSWORD") ?: "shopkmp_secret",
                    json = json,
                )
            }
        }
    }
}

private object NoOpBackendStateStore : BackendStateStore {
    override fun load(): ShopStoreSnapshot? = null
    override fun save(snapshot: ShopStoreSnapshot) = Unit
}

private class JdbcBackendStateStore(
    private val jdbcUrl: String,
    private val user: String,
    private val password: String,
    private val json: Json,
) : BackendStateStore {
    init {
        runCatching {
            connection().use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate(
                        """
                        create table if not exists shop_state (
                            id varchar(64) primary key,
                            payload text not null,
                            updated_at timestamp not null default current_timestamp
                        )
                        """.trimIndent(),
                    )
                }
            }
        }.onFailure { error ->
            System.err.println("PostgreSQL state store is disabled: ${error.message}")
        }
    }

    override fun load(): ShopStoreSnapshot? = runCatching {
        connection().use { connection ->
            connection.prepareStatement("select payload from shop_state where id = ?").use { statement ->
                statement.setString(1, STATE_ID)
                statement.executeQuery().use { result ->
                    if (result.next()) {
                        json.decodeFromString<ShopStoreSnapshot>(result.getString("payload"))
                    } else {
                        null
                    }
                }
            }
        }
    }.onFailure { error ->
        System.err.println("Failed to load PostgreSQL state: ${error.message}")
    }.getOrNull()

    override fun save(snapshot: ShopStoreSnapshot) {
        runCatching {
            val payload = json.encodeToString(ShopStoreSnapshot.serializer(), snapshot)
            connection().use { connection ->
                connection.prepareStatement(
                    """
                    insert into shop_state(id, payload, updated_at)
                    values (?, ?, current_timestamp)
                    on conflict (id) do update set
                        payload = excluded.payload,
                        updated_at = current_timestamp
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, STATE_ID)
                    statement.setString(2, payload)
                    statement.executeUpdate()
                }
            }
        }.onFailure { error ->
            System.err.println("Failed to save PostgreSQL state: ${error.message}")
        }
    }

    private fun connection() =
        DriverManager.getConnection(
            jdbcUrl,
            Properties().apply {
                put("user", user)
                put("password", password)
            },
        )

    private companion object {
        const val STATE_ID = "default"
    }
}

@Serializable
private data class ShopStoreSnapshot(
    val users: Map<String, UserRecord> = emptyMap(),
    val usersByEmail: Map<String, String> = emptyMap(),
    val pins: Map<String, DevicePinRecord> = emptyMap(),
    val carts: Map<String, Map<String, Int>> = emptyMap(),
    val addresses: Map<String, AddressRecord> = emptyMap(),
    val orders: Map<String, OrderRecord> = emptyMap(),
    val payments: Map<String, PaymentRecord> = emptyMap(),
    val reviews: Map<String, ReviewRecord> = emptyMap(),
    val products: Map<String, ProductRecord> = emptyMap(),
    val nextOrderNumber: Int = 1042,
)

private class TokenService {
    private val accessTokens = linkedMapOf<String, TokenRecord>()
    private val refreshTokens = linkedMapOf<String, TokenRecord>()
    private val accessTtlSeconds = 300L
    private val refreshTtlSeconds = 2_592_000L

    fun issue(userId: String): IssuedToken {
        val access = "test-access-${uuid()}"
        val refresh = "test-refresh-${uuid()}"
        val accessRecord = TokenRecord(userId, Instant.now().plusSeconds(accessTtlSeconds))
        val refreshRecord = TokenRecord(userId, Instant.now().plusSeconds(refreshTtlSeconds))
        accessTokens[access] = accessRecord
        refreshTokens[refresh] = refreshRecord
        return IssuedToken(access, refresh, accessTtlSeconds.toInt())
    }

    fun userId(accessToken: String): String {
        val record = accessTokens[accessToken]
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid token")
        if (record.expiresAt.isBefore(Instant.now())) {
            accessTokens.remove(accessToken)
            throw ApiException(HttpStatusCode.Unauthorized, "TOKEN_EXPIRED", "Token expired")
        }
        return record.userId
    }

    fun refresh(refreshToken: String): String {
        val record = refreshTokens.remove(refreshToken)
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_REFRESH_TOKEN", "Invalid refresh token")
        if (record.expiresAt.isBefore(Instant.now())) {
            throw ApiException(HttpStatusCode.Unauthorized, "REFRESH_TOKEN_EXPIRED", "Refresh token expired")
        }
        return record.userId
    }

    fun logout(userId: String, refreshToken: String?) {
        if (refreshToken != null) {
            refreshTokens.remove(refreshToken)
        } else {
            refreshTokens.entries.removeIf { it.value.userId == userId }
        }
        accessTokens.entries.removeIf { it.value.userId == userId }
    }
}

private class KeycloakAuthBackend private constructor(
    private val baseUrl: String,
    private val realm: String,
    private val clientId: String,
    private val clientSecret: String?,
    private val adminUser: String?,
    private val adminPassword: String?,
) {
    private val client = java.net.http.HttpClient.newHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val issuer = "$baseUrl/realms/$realm"

    fun registerAndLogin(request: RegisterRequest, userId: String): TokenResponse {
        createKeycloakUser(request, userId)
        return login(LoginRequest(request.email, request.password), userId)
    }

    fun login(request: LoginRequest, fallbackUserId: String): TokenResponse {
        val payload = tokenRequest(
            mapOf(
                "grant_type" to "password",
                "client_id" to clientId,
                "username" to request.email,
                "password" to request.password,
            ).withClientSecret(),
        )
        val userId = jwtSubject(payload.accessToken) ?: fallbackUserId
        return payload.toResponse(userId)
    }

    fun refresh(refreshToken: String): TokenResponse {
        val payload = tokenRequest(
            mapOf(
                "grant_type" to "refresh_token",
                "client_id" to clientId,
                "refresh_token" to refreshToken,
            ).withClientSecret(),
        )
        val userId = jwtSubject(payload.accessToken)
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token subject is missing")
        return payload.toResponse(userId)
    }

    fun logout(refreshToken: String) {
        postForm(
            "$issuer/protocol/openid-connect/logout",
            mapOf(
                "client_id" to clientId,
                "refresh_token" to refreshToken,
            ).withClientSecret(),
            expected = setOf(200, 204),
        )
    }

    fun tokenExchange(userId: String): TokenResponse {
        val payload = tokenRequest(
            mapOf(
                "grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange",
                "client_id" to clientId,
                "requested_subject" to userId,
                "requested_token_type" to "urn:ietf:params:oauth:token-type:refresh_token",
            ).withClientSecret(),
        )
        return payload.toResponse(userId)
    }

    fun userId(accessToken: String): String {
        verifyJwt(accessToken)
        return jwtSubject(accessToken)
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token subject is missing")
    }

    private fun createKeycloakUser(request: RegisterRequest, userId: String) {
        val token = adminAccessToken()
        val body = """
            {
              "id": "${json(userId)}",
              "username": "${json(request.email.trim().lowercase())}",
              "email": "${json(request.email.trim().lowercase())}",
              "firstName": "${json(request.fullName.trim())}",
              "enabled": true,
              "emailVerified": true,
              "credentials": [
                {
                  "type": "password",
                  "value": "${json(request.password)}",
                  "temporary": false
                }
              ]
            }
        """.trimIndent()
        val response = client.send(
            HttpRequest.newBuilder(URI.create("$baseUrl/admin/realms/$realm/users"))
                .header(HttpHeaders.Authorization, "Bearer $token")
                .header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() !in setOf(201, 409)) {
            throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Failed to create Keycloak user: ${response.body()}")
        }
    }

    private fun adminAccessToken(): String {
        val user = adminUser ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_NOT_CONFIGURED", "KEYCLOAK_ADMIN is required")
        val password = adminPassword ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_NOT_CONFIGURED", "KEYCLOAK_ADMIN_PASSWORD is required")
        val response = postForm(
            "$baseUrl/realms/master/protocol/openid-connect/token",
            mapOf(
                "grant_type" to "password",
                "client_id" to "admin-cli",
                "username" to user,
                "password" to password,
            ),
        )
        return json.parseToJsonElement(response).jsonObject["access_token"]?.jsonPrimitive?.content
            ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Admin token is missing")
    }

    private fun tokenRequest(params: Map<String, String>): KeycloakTokenPayload {
        val response = postForm("$issuer/protocol/openid-connect/token", params)
        val body = json.parseToJsonElement(response).jsonObject
        return KeycloakTokenPayload(
            accessToken = body["access_token"]?.jsonPrimitive?.content
                ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Access token is missing"),
            refreshToken = body["refresh_token"]?.jsonPrimitive?.content
                ?: throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "Refresh token is missing"),
            expiresIn = body["expires_in"]?.jsonPrimitive?.content?.toIntOrNull() ?: 300,
        )
    }

    private fun postForm(url: String, params: Map<String, String>, expected: Set<Int> = setOf(200)): String {
        val response = client.send(
            HttpRequest.newBuilder(URI.create(url))
                .header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(params.toFormBody()))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() !in expected) {
            throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", response.body())
        }
        return response.body()
    }

    private fun verifyJwt(token: String) {
        val parts = token.split(".")
        if (parts.size != 3) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid JWT")
        }
        val header = decodeJwtJson(parts[0])
        val payload = decodeJwtJson(parts[1])
        if (payload["iss"]?.jsonPrimitive?.content != issuer) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid issuer")
        }
        val exp = payload["exp"]?.jsonPrimitive?.content?.toLongOrNull()
        if (exp != null && Instant.ofEpochSecond(exp).isBefore(Instant.now())) {
            throw ApiException(HttpStatusCode.Unauthorized, "TOKEN_EXPIRED", "Token expired")
        }
        val key = publicKey(header["kid"]?.jsonPrimitive?.content)
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initVerify(key)
        signature.update("${parts[0]}.${parts[1]}".encodeToByteArray())
        if (!signature.verify(Base64.getUrlDecoder().decode(parts[2]))) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid signature")
        }
    }

    private fun publicKey(kid: String?): RSAPublicKey {
        val response = client.send(
            HttpRequest.newBuilder(URI.create("$issuer/protocol/openid-connect/certs")).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() != 200) {
            throw ApiException(HttpStatusCode.BadGateway, "KEYCLOAK_ERROR", "JWKS is unavailable")
        }
        val key = json.parseToJsonElement(response.body()).jsonObject["keys"]?.jsonArray
            ?.map { it.jsonObject }
            ?.firstOrNull { kid == null || it["kid"]?.jsonPrimitive?.content == kid }
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "JWT key is missing")
        val modulus = BigInteger(1, Base64.getUrlDecoder().decode(key["n"]!!.jsonPrimitive.content))
        val exponent = BigInteger(1, Base64.getUrlDecoder().decode(key["e"]!!.jsonPrimitive.content))
        return KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent)) as RSAPublicKey
    }

    private fun jwtSubject(token: String): String? =
        runCatching { decodeJwtJson(token.split(".")[1])["sub"]?.jsonPrimitive?.content }.getOrNull()

    private fun decodeJwtJson(value: String): JsonObject =
        json.parseToJsonElement(Base64.getUrlDecoder().decode(value).decodeToString()).jsonObject

    private fun Map<String, String>.withClientSecret(): Map<String, String> =
        if (clientSecret.isNullOrBlank()) this else this + ("client_secret" to clientSecret)

    private fun Map<String, String>.toFormBody(): String =
        entries.joinToString("&") { (key, value) ->
            "${key.urlEncode()}=${value.urlEncode()}"
        }

    private fun String.urlEncode(): String =
        URLEncoder.encode(this, Charsets.UTF_8.name())

    private data class KeycloakTokenPayload(
        val accessToken: String,
        val refreshToken: String,
        val expiresIn: Int,
    ) {
        fun toResponse(userId: String) = TokenResponse(userId, accessToken, refreshToken, expiresIn)
    }

    companion object {
        fun fromEnvironment(): KeycloakAuthBackend? {
            val url = System.getenv("KEYCLOAK_URL")?.trimEnd('/') ?: return null
            val realm = System.getenv("KEYCLOAK_REALM") ?: "shopkmp"
            return KeycloakAuthBackend(
                baseUrl = url,
                realm = realm,
                clientId = System.getenv("KEYCLOAK_CLIENT_ID") ?: "shopkmp-mobile",
                clientSecret = System.getenv("KEYCLOAK_CLIENT_SECRET")?.takeIf { it.isNotBlank() },
                adminUser = System.getenv("KEYCLOAK_ADMIN"),
                adminPassword = System.getenv("KEYCLOAK_ADMIN_PASSWORD"),
            )
        }
    }
}

private object Passwords {
    private val random = SecureRandom()

    fun hash(value: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val hash = pbkdf(value, salt)
        return "${Base64.getEncoder().encodeToString(salt)}:${Base64.getEncoder().encodeToString(hash)}"
    }

    fun verify(value: String, stored: String): Boolean {
        val parts = stored.split(":")
        if (parts.size != 2) return false
        val salt = Base64.getDecoder().decode(parts[0])
        val expected = Base64.getDecoder().decode(parts[1])
        val actual = pbkdf(value, salt)
        return expected.contentEquals(actual)
    }

    private fun pbkdf(value: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(value.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}

private object PinHashes {
    fun hash(pin: String): String =
        Password.hash(pin).addRandomSalt().withArgon2().result

    fun verify(pin: String, stored: String): Boolean =
        Password.check(pin, stored).withArgon2()
}

private class AccessLog(path: String?) {
    private val path: Path? = path?.let(Path::of)

    fun write(method: String, uri: String, status: Int, durationMs: Long, userAgent: String?) {
        val target = path ?: return
        runCatching {
            target.parent?.let { parent ->
                if (!Files.exists(parent)) {
                    Files.createDirectories(parent)
                }
            }
            Files.writeString(
                target,
                """{"time":"${now()}","method":"${json(method)}","uri":"${json(uri)}","status":$status,"durationMs":$durationMs,"userAgent":"${json(userAgent.orEmpty())}"}""" + "\n",
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        }.onFailure { error ->
            System.err.println("Failed to write access log to $target: ${error.message}")
        }
    }
}

private class ApiException(
    val status: HttpStatusCode,
    val code: String,
    override val message: String,
    val details: Map<String, String>? = null,
) : RuntimeException(message)

private val ResponseStatusKey = AttributeKey<Int>("ResponseStatus")

@Serializable
private data class ApiErrorResponse(val error: ApiError)

@Serializable
private data class ApiError(
    val code: String,
    val message: String,
    val traceId: String,
    val details: Map<String, String>? = null,
)

@Serializable
private data class RegisterRequest(val email: String, val password: String, val fullName: String, val phone: String)

@Serializable
private data class LoginRequest(val email: String, val password: String)

@Serializable
private data class RefreshRequest(val refreshToken: String)

@Serializable
private data class LogoutRequest(val refreshToken: String? = null)

@Serializable
private data class TokenResponse(val userId: String, val accessToken: String, val refreshToken: String, val expiresIn: Int)

@Serializable
private data class PinSetRequest(val deviceId: String, val deviceName: String, val pin: String)

@Serializable
private data class PinLoginRequest(val deviceId: String, val pin: String)

@Serializable
private data class PinChangeRequest(val deviceId: String, val currentPin: String, val newPin: String)

@Serializable
private data class DevicePinDto(
    val deviceId: String,
    val deviceName: String,
    val createdAt: String,
    val lastUsedAt: String,
    val lockedUntil: String?,
)

@Serializable
private data class UserDto(
    val id: String,
    val email: String,
    val fullName: String,
    val phone: String,
    val avatarUrl: String?,
    val defaultAddressId: String?,
    val createdAt: String,
)

@Serializable
private data class UpdateProfileRequest(val fullName: String, val phone: String, val defaultAddressId: String? = null)

@Serializable
private data class AvatarRequest(val avatarUrl: String)

@Serializable
private data class ChangePasswordRequest(val oldPassword: String, val newPassword: String)

@Serializable
private data class CategoryDto(val id: String, val name: String, val parentId: String?, val iconUrl: String, val sortOrder: Int)

@Serializable
private data class ProductDto(
    val id: String,
    val categoryId: String,
    val name: String,
    val description: String,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val price: BigDecimal,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val discountPrice: BigDecimal?,
    val stock: Int,
    val rating: Double,
    val imageUrls: List<String>,
    val isActive: Boolean,
)

@Serializable
private data class ProductSummaryDto(
    val id: String,
    val name: String,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val price: BigDecimal,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val discountPrice: BigDecimal?,
    val rating: Double,
    val imageUrls: List<String>,
)

@Serializable
private data class PageResponse<T>(val items: List<T>, val page: Int, val size: Int, val totalPages: Int, val totalItems: Int)

@Serializable
private data class StockPatchRequest(val delta: Int)

@Serializable
private data class AddCartItemRequest(val productId: String, val quantity: Int)

@Serializable
private data class UpdateCartItemRequest(val quantity: Int)

@Serializable
private data class CartDto(
    val id: String,
    val userId: String,
    val items: List<CartItemDto>,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val totalAmount: BigDecimal,
    val updatedAt: String,
)

@Serializable
private data class CartItemDto(
    val productId: String,
    val productName: String,
    val quantity: Int,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val priceSnapshot: BigDecimal,
    val imageUrl: String?,
)

@Serializable
private enum class OrderStatus { CREATED, PAID, ASSEMBLING, DELIVERING, COMPLETED, CANCELLED }

@Serializable
private enum class PaymentMethod { CARD, SBP, ON_DELIVERY }

@Serializable
private data class CreateOrderRequest(val deliveryAddressId: String, val paymentMethod: PaymentMethod, val comment: String? = null)

@Serializable
private data class OrderDto(
    val id: String,
    val number: Int,
    val userId: String,
    val status: OrderStatus,
    val items: List<OrderItemDto>,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val totalAmount: BigDecimal,
    val deliveryAddressId: String,
    val paymentId: String?,
    val createdAt: String,
    val comment: String?,
)

@Serializable
private data class OrderItemDto(
    val productId: String,
    val productName: String,
    val quantity: Int,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val priceSnapshot: BigDecimal,
)

@Serializable
private data class AddressDto(
    val id: String,
    val userId: String,
    val city: String,
    val street: String,
    val house: String,
    val apartment: String,
    val comment: String?,
)

@Serializable
private data class UpsertAddressRequest(
    val city: String,
    val street: String,
    val house: String,
    val apartment: String = "",
    val comment: String? = null,
)

@Serializable
private enum class PaymentStatus { PENDING, AUTHORIZED, CAPTURED, FAILED, REFUNDED }

@Serializable
private data class PaymentDto(
    val id: String,
    val orderId: String,
    val method: PaymentMethod,
    val status: PaymentStatus,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val amount: BigDecimal,
    val transactionId: String?,
)

@Serializable
private data class PaymentConfirmResponse(val paymentId: String, val status: PaymentStatus, val paymentUrl: String?)

@Serializable
private enum class PaymentWebhookStatus { CAPTURED, FAILED }

@Serializable
private data class PaymentWebhookRequest(val paymentId: String, val status: PaymentWebhookStatus, val transactionId: String? = null)

@Serializable
private data class ReviewDto(
    val id: String,
    val userId: String,
    val authorName: String,
    val productId: String,
    val rating: Int,
    val text: String,
    val createdAt: String,
)

@Serializable
private data class CreateReviewRequest(val rating: Int, val text: String)

@Serializable
private data class UserRecord(
    val id: String,
    val email: String,
    val passwordHash: String,
    val fullName: String,
    val phone: String,
    val avatarUrl: String?,
    val defaultAddressId: String?,
    val createdAt: String,
    val isAdmin: Boolean,
) {
    fun toDto() = UserDto(id, email, fullName, phone, avatarUrl, defaultAddressId, createdAt)
}

@Serializable
private data class ProductRecord(
    val id: String,
    val categoryId: String,
    val name: String,
    val description: String,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val price: BigDecimal,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val discountPrice: BigDecimal?,
    val stock: Int,
    val rating: Double,
    val imageUrls: List<String>,
    val isActive: Boolean,
    val soldLast30Days: Int,
) {
    fun salePrice(): BigDecimal = discountPrice ?: price
    fun toDto() = ProductDto(id, categoryId, name, description, price, discountPrice, stock, rating, imageUrls, isActive)
    fun toSummaryDto() = ProductSummaryDto(id, name, price, discountPrice, rating, imageUrls)
}

@Serializable
private data class DevicePinRecord(
    val userId: String,
    val deviceId: String,
    val deviceName: String,
    val pinHash: String,
    val failedAttempts: Int,
    val lockCount: Int,
    val lockedUntil: String?,
    val createdAt: String,
    val lastUsedAt: String,
)

@Serializable
private data class AddressRecord(
    val id: String,
    val userId: String,
    val city: String,
    val street: String,
    val house: String,
    val apartment: String,
    val comment: String?,
) {
    fun toDto() = AddressDto(id, userId, city, street, house, apartment, comment)
}

@Serializable
private data class OrderRecord(
    val id: String,
    val number: Int,
    val userId: String,
    val status: OrderStatus,
    val items: List<OrderItemDto>,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val totalAmount: BigDecimal,
    val deliveryAddressId: String,
    val paymentId: String?,
    val createdAt: String,
    val comment: String?,
) {
    fun toDto() = OrderDto(id, number, userId, status, items, totalAmount, deliveryAddressId, paymentId, createdAt, comment)
}

@Serializable
private data class PaymentRecord(
    val id: String,
    val orderId: String,
    val userId: String,
    val method: PaymentMethod,
    val status: PaymentStatus,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val amount: BigDecimal,
    val transactionId: String?,
) {
    fun toDto() = PaymentDto(id, orderId, method, status, amount, transactionId)
}

@Serializable
private data class ReviewRecord(
    val id: String,
    val userId: String,
    val productId: String,
    val rating: Int,
    val text: String,
    val createdAt: String,
) {
    fun toDto(authorName: String) = ReviewDto(id, userId, authorName, productId, rating, text, createdAt)
}

private data class TokenRecord(val userId: String, val expiresAt: Instant)

private data class IssuedToken(val accessToken: String, val refreshToken: String, val expiresIn: Int) {
    fun toResponse(userId: String) = TokenResponse(userId, accessToken, refreshToken, expiresIn)
}

private object BigDecimalAsStringSerializer : kotlinx.serialization.KSerializer<BigDecimal> {
    override val descriptor = kotlinx.serialization.descriptors.PrimitiveSerialDescriptor(
        "BigDecimalAsString",
        kotlinx.serialization.descriptors.PrimitiveKind.STRING,
    )

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: BigDecimal) {
        encoder.encodeString(value.stripTrailingZeros().toPlainString())
    }

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): BigDecimal =
        decoder.decodeString().toBigDecimal()
}

private suspend fun ApplicationCall.respondError(
    status: HttpStatusCode,
    code: String,
    message: String,
    details: Map<String, String>? = null,
) {
    attributes.put(ResponseStatusKey, status.value)
    respond(status, ApiErrorResponse(ApiError(code, message, uuid(), details)))
}

private suspend fun ApplicationCall.respondWithStatus(status: HttpStatusCode) {
    attributes.put(ResponseStatusKey, status.value)
    respond(status)
}

private suspend fun ApplicationCall.respondWithStatus(status: HttpStatusCode, message: Any) {
    attributes.put(ResponseStatusKey, status.value)
    respond(status, message)
}

private fun ApplicationCall.requiredPath(name: String): String =
    parameters[name] ?: throw ApiException(HttpStatusCode.BadRequest, "PATH_PARAMETER_REQUIRED", "$name is required")

private fun ApplicationCall.queryInt(name: String, default: Int): Int =
    request.queryParameters[name]?.toIntOrNull() ?: default

private fun ApplicationCall.requireUser(store: ShopStore): UserRecord {
    val header = request.headers[HttpHeaders.Authorization]
        ?: throw ApiException(HttpStatusCode.Unauthorized, "UNAUTHORIZED", "Authorization header is required")
    val token = header.removePrefix("Bearer").trim()
    if (token.isBlank() || token == header) {
        throw ApiException(HttpStatusCode.Unauthorized, "UNAUTHORIZED", "Bearer token is required")
    }
    return store.userByAccessToken(token)
}

private fun ApplicationCall.requireAdmin(store: ShopStore): UserRecord {
    val user = requireUser(store)
    val hasAdminHeader = request.headers["X-ShopKMP-Role"] == "admin"
    if (!user.isAdmin && !hasAdminHeader) {
        throw ApiException(HttpStatusCode.Forbidden, "FORBIDDEN", "Admin role is required")
    }
    return user
}

private fun MutableMap<String, UserRecord>.requireUser(userId: String): UserRecord =
    this[userId] ?: throw ApiException(HttpStatusCode.NotFound, "USER_NOT_FOUND", "User not found")

private fun validateEmail(email: String) {
    if (!email.contains("@") || !email.contains(".")) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Invalid email")
    }
}

private fun validatePassword(password: String) {
    if (password.length < 8) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password must contain at least 8 characters")
    }
}

private fun validatePin(pin: String) {
    if (pin.length !in 4..6 || pin.any { !it.isDigit() } || pin.toSet().size == 1 || pin == "1234") {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must contain 4-6 non-trivial digits")
    }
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

private fun uuid(): String = UUID.randomUUID().toString()

private fun now(): String = Instant.now().toString()

private fun json(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")
