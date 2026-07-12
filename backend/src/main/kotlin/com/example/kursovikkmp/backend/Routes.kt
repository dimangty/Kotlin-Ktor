package com.example.kursovikkmp.backend

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.content.streamProvider
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/** Публичные auth-маршруты (не требуют токена): регистрация, вход, refresh, вход по PIN. */
internal fun Route.authPublicRoutes(userService: UserService) {
    route("/auth") {
        post("/register") {
            val request = call.receive<RegisterRequest>()
            call.respondWithStatus(HttpStatusCode.Created, userService.register(request))
        }
        post("/login") {
            call.respond(userService.login(call.receive()))
        }
        post("/refresh") {
            call.respond(userService.refresh(call.receive()))
        }
        post("/pin/login") {
            call.respond(userService.loginByPin(call.receive()))
        }
    }
}

/** Защищённые auth-маршруты: сессия, выход и управление PIN-кодами устройств. */
internal fun Route.authProtectedRoutes(userService: UserService) {
    route("/auth") {
        get("/session") {
            val user = call.requireUser(userService)
            val deviceId = call.request.queryParameters["deviceId"]
            call.respond(userService.sessionResponse(user.id, deviceId))
        }
        post("/logout") {
            val user = call.requireUser(userService)
            val request = runCatching { call.receive<LogoutRequest>() }.getOrDefault(LogoutRequest())
            userService.logout(user.id, request.refreshToken)
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
        post("/pin") {
            val user = call.requireUser(userService)
            userService.createPin(user.id, call.receive())
            call.respondWithStatus(HttpStatusCode.Created)
        }
        put("/pin") {
            val user = call.requireUser(userService)
            userService.changePin(user.id, call.receive())
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
        delete("/pin") {
            val user = call.requireUser(userService)
            val deviceId = call.request.queryParameters["deviceId"]
                ?: throw ApiException(HttpStatusCode.BadRequest, "DEVICE_ID_REQUIRED", "deviceId is required")
            userService.deletePin(user.id, deviceId)
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
        get("/pin/devices") {
            val user = call.requireUser(userService)
            call.respond(userService.getPinDevices(user.id))
        }
        delete("/pin/devices/{deviceId}") {
            val user = call.requireUser(userService)
            userService.deletePin(user.id, call.requiredPath("deviceId"))
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

/** Маршруты профиля текущего пользователя: чтение, обновление, аватар, смена пароля. */
internal fun Route.userRoutes(userService: UserService) {
    route("/users/me") {
        get {
            call.respond(userService.userDto(call.requireUser(userService).id))
        }
        put {
            val user = call.requireUser(userService)
            call.respond(userService.updateProfile(user.id, call.receive()))
        }
        // Загрузка аватара: принимает либо multipart-файл (с проверкой размера и
        // формата по магическим байтам), либо JSON с готовым URL.
        put("/avatar") {
            val user = call.requireUser(userService)
            val avatarUrl = if (call.request.headers[HttpHeaders.ContentType]?.contains("multipart/form-data") == true) {
                val contentLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (contentLength != null && contentLength > AppConstants.AVATAR_MAX_BYTES) {
                    throw ApiException(HttpStatusCode.PayloadTooLarge, "FILE_TOO_LARGE", "File exceeds 5 MB limit")
                }
                var fileBytes: ByteArray? = null
                call.receiveMultipart().forEachPart { part ->
                    if (part is PartData.FileItem) {
                        try {
                            val contentTypeReceived = part.contentType?.toString()
                            if (contentTypeReceived != null && !contentTypeReceived.startsWith("image/")) {
                                throw ApiException(HttpStatusCode.UnsupportedMediaType, "INVALID_FILE_TYPE", "Only image files are allowed")
                            }
                            fileBytes = readStreamWithLimit(part.streamProvider(), AppConstants.AVATAR_MAX_BYTES)
                        } finally {
                            part.dispose()
                        }
                    } else {
                        part.dispose()
                    }
                }
                if (fileBytes == null || fileBytes.isEmpty()) {
                    throw ApiException(HttpStatusCode.BadRequest, "FILE_REQUIRED", "No file uploaded")
                }
                val ext = detectImageFormat(fileBytes)
                    ?: throw ApiException(HttpStatusCode.UnsupportedMediaType, "INVALID_FILE_TYPE", "File is not a recognized image format")
                val serverName = "${uuid()}.$ext"
                saveAvatar(user.id, serverName, fileBytes)
                "/uploads/users/${user.id}/$serverName"
            } else {
                call.receive<AvatarRequest>().avatarUrl
            }
            call.respond(userService.updateAvatar(user.id, avatarUrl))
        }
        post("/change-password") {
            val user = call.requireUser(userService)
            userService.changePassword(user.id, call.receive())
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

/** Публичные маршруты категорий каталога. */
internal fun Route.categoryRoutes(catalogService: CatalogService) {
    route("/categories") {
        get {
            call.respond(catalogService.getCategories(parentId = null))
        }
        get("/{id}") {
            call.respond(catalogService.getCategory(call.requiredPath("id")))
        }
        get("/{id}/children") {
            call.respond(catalogService.getCategories(parentId = call.requiredPath("id")))
        }
    }
}

/** Публичные маршруты товаров: поиск, популярные, списки, карточка и отзывы. */
internal fun Route.productPublicRoutes(catalogService: CatalogService, searchService: SearchService, reviewService: ReviewService) {
    route("/products") {
        get("/search") {
            call.respond(
                searchService.searchProducts(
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
            call.respond(searchService.popularProducts(call.queryInt("limit", 10)))
        }
        get {
            call.respond(
                catalogService.listProducts(
                    categoryId = call.request.queryParameters["categoryId"],
                    page = call.queryInt("page", 0),
                    size = call.queryInt("size", 20),
                    sort = call.request.queryParameters["sort"],
                ),
            )
        }
        get("/{id}") {
            call.respond(catalogService.getProduct(call.requiredPath("id")))
        }
        get("/{id}/reviews") {
            call.respond(
                reviewService.getReviews(
                    productId = call.requiredPath("id"),
                    page = call.queryInt("page", 0),
                    size = call.queryInt("size", 20),
                ),
            )
        }
    }
}

/**
 * Защищённые маршруты товаров: изменение остатков и CRUD товаров (только admin),
 * создание отзывов. Все административные действия пишутся в audit-лог.
 */
internal fun Route.productProtectedRoutes(userService: UserService, catalogService: CatalogService, reviewService: ReviewService, adminAuditLog: AdminAuditLog) {
    route("/products") {
        patch("/{id}/stock") {
            val admin = call.requireAdmin(userService)
            val productId = call.requiredPath("id")
            val request = call.receive<StockPatchRequest>()
            val result = catalogService.patchStock(productId, request.delta)
            adminAuditLog.write("PATCH_STOCK", admin.id, "product", productId, "{\"delta\":${request.delta}}", call.traceId())
            call.respond(result)
        }
        post("/{id}/reviews") {
            val user = call.requireUser(userService)
            call.respondWithStatus(HttpStatusCode.Created, reviewService.createReview(user.id, call.requiredPath("id"), call.receive()))
        }
    }
    route("/admin/products") {
        post {
            val admin = call.requireAdmin(userService)
            val request = call.receive<CreateProductRequest>()
            val result = catalogService.createProduct(request)
            adminAuditLog.write("CREATE_PRODUCT", admin.id, "product", result.id, null, call.traceId())
            call.respondWithStatus(HttpStatusCode.Created, result)
        }
        put("/{id}") {
            val admin = call.requireAdmin(userService)
            val productId = call.requiredPath("id")
            val request = call.receive<UpdateProductRequest>()
            val result = catalogService.updateProduct(productId, request)
            adminAuditLog.write("UPDATE_PRODUCT", admin.id, "product", productId, null, call.traceId())
            call.respond(result)
        }
        delete("/{id}") {
            val admin = call.requireAdmin(userService)
            val productId = call.requiredPath("id")
            catalogService.deleteProduct(productId)
            adminAuditLog.write("DELETE_PRODUCT", admin.id, "product", productId, null, call.traceId())
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

/** Маршруты корзины текущего пользователя. Добавление позиции поддерживает Idempotency-Key. */
internal fun Route.cartRoutes(userService: UserService, cartService: CartService) {
    route("/cart") {
        get {
            val user = call.requireUser(userService)
            call.respond(cartService.getCart(user.id))
        }
        post("/items") {
            val user = call.requireUser(userService)
            val idempotencyKey = call.request.headers["Idempotency-Key"]
            call.respond(cartService.addCartItem(user.id, call.receive(), idempotencyKey))
        }
        patch("/items/{productId}") {
            val user = call.requireUser(userService)
            call.respond(cartService.updateCartItem(user.id, call.requiredPath("productId"), call.receive()))
        }
        delete("/items/{productId}") {
            val user = call.requireUser(userService)
            call.respond(cartService.removeCartItem(user.id, call.requiredPath("productId")))
        }
        delete {
            val user = call.requireUser(userService)
            cartService.clearCart(user.id)
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

/**
 * Маршруты заказов: создание (с Idempotency-Key), список, карточка, отмена;
 * смена статуса доступна только администратору и записывается в audit-лог.
 */
internal fun Route.orderRoutes(userService: UserService, orderService: OrderService, adminAuditLog: AdminAuditLog) {
    route("/orders") {
        post {
            val user = call.requireUser(userService)
            val idempotencyKey = call.request.headers["Idempotency-Key"]
            call.respondWithStatus(HttpStatusCode.Created, orderService.createOrder(user.id, call.receive(), idempotencyKey))
        }
        get {
            val user = call.requireUser(userService)
            call.respond(
                orderService.listOrders(
                    userId = user.id,
                    page = call.queryInt("page", 0),
                    size = call.queryInt("size", 20),
                    status = call.request.queryParameters["status"],
                ),
            )
        }
        get("/{id}") {
            val user = call.requireUser(userService)
            call.respond(orderService.getOrder(user.id, call.requiredPath("id")))
        }
        post("/{id}/status") {
            val admin = call.requireAdmin(userService)
            val orderId = call.requiredPath("id")
            val request = call.receive<OrderStatusTransitionRequest>()
            val result = orderService.transitionOrderStatus(orderId, request.status)
            adminAuditLog.write("TRANSITION_ORDER_STATUS", admin.id, "order", orderId, "{\"status\":\"${request.status.name}\"}", call.traceId())
            call.respond(result)
        }
        post("/{id}/cancel") {
            val user = call.requireUser(userService)
            call.respond(orderService.cancelOrder(user.id, call.requiredPath("id")))
        }
    }
}

/** Маршруты адресов доставки текущего пользователя (CRUD). */
internal fun Route.addressRoutes(userService: UserService, addressService: AddressService) {
    route("/addresses") {
        get {
            val user = call.requireUser(userService)
            call.respond(addressService.getAddresses(user.id))
        }
        post {
            val user = call.requireUser(userService)
            call.respondWithStatus(HttpStatusCode.Created, addressService.createAddress(user.id, call.receive()))
        }
        put("/{id}") {
            val user = call.requireUser(userService)
            call.respond(addressService.updateAddress(user.id, call.requiredPath("id"), call.receive()))
        }
        delete("/{id}") {
            val user = call.requireUser(userService)
            addressService.deleteAddress(user.id, call.requiredPath("id"))
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

/**
 * Публичный вебхук платёжного шлюза. Запрос принимается только с корректной
 * HMAC-подписью; повторная доставка того же webhookId отклоняется (идемпотентность).
 */
internal fun Route.paymentPublicRoutes(paymentService: PaymentService, appConfig: AppConfig? = null) {
    route("/payments") {
        post("/webhook") {
            val body = call.receiveText()
            val webhookId = validateWebhookSignature(call, body, appConfig)
            val processed = paymentService.paymentWebhookAtomic(webhookJson.decodeFromString(body), webhookId)
            if (!processed) {
                throw ApiException(HttpStatusCode.Conflict, "ALREADY_PROCESSED", "Webhook already processed")
            }
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
    }
}

/** Защищённые маршруты платежей: просмотр, подтверждение; возврат — только admin. */
internal fun Route.paymentProtectedRoutes(userService: UserService, paymentService: PaymentService, adminAuditLog: AdminAuditLog) {
    route("/payments") {
        get("/{id}") {
            val user = call.requireUser(userService)
            call.respond(paymentService.getPayment(user.id, call.requiredPath("id")))
        }
        post("/{id}/confirm") {
            val user = call.requireUser(userService)
            call.respond(paymentService.confirmPayment(user.id, call.requiredPath("id")))
        }
        post("/{id}/refund") {
            val admin = call.requireAdmin(userService)
            val paymentId = call.requiredPath("id")
            val result = paymentService.refundPayment(paymentId)
            adminAuditLog.write("REFUND_PAYMENT", admin.id, "payment", paymentId, null, call.traceId())
            call.respond(result)
        }
    }
}

/** Удаление отзыва: доступно автору отзыва или администратору. */
internal fun Route.reviewRoutes(userService: UserService, reviewService: ReviewService) {
    delete("/reviews/{id}") {
        val user = call.requireUser(userService)
        reviewService.deleteReview(user, call.requiredPath("id"))
        call.respondWithStatus(HttpStatusCode.NoContent)
    }
}

/** Обязательный path-параметр; при отсутствии — 400 PATH_PARAMETER_REQUIRED. */
private fun ApplicationCall.requiredPath(name: String): String =
    parameters[name] ?: throw ApiException(HttpStatusCode.BadRequest, "PATH_PARAMETER_REQUIRED", "$name is required")

/** traceId текущего запроса (для audit-лога). */
private fun ApplicationCall.traceId(): String =
    attributes.getOrNull(TraceIdKey) ?: uuid()

/** Целочисленный query-параметр со значением по умолчанию. */
private fun ApplicationCall.queryInt(name: String, default: Int): Int =
    request.queryParameters[name]?.toIntOrNull() ?: default

/**
 * Возвращает аутентифицированного пользователя запроса.
 * Сначала используется JWTPrincipal, проставленный плагином Keycloak;
 * иначе токен берётся из заголовка Authorization и проверяется вручную.
 */
private suspend fun ApplicationCall.requireUser(userService: UserService): UserRecord {
    val principal = principal<JWTPrincipal>()
    if (principal != null) {
        val userId = principal.payload.subject
            ?: throw ApiException(HttpStatusCode.Unauthorized, "UNAUTHORIZED", "Token subject is missing")
        return userService.userById(userId)
    }
    val header = request.headers[HttpHeaders.Authorization]
        ?: throw ApiException(HttpStatusCode.Unauthorized, "UNAUTHORIZED", "Authorization header is required")
    val token = header.removePrefix("Bearer").trim()
    if (token.isBlank() || token == header) {
        throw ApiException(HttpStatusCode.Unauthorized, "UNAUTHORIZED", "Bearer token is required")
    }
    return userService.userByAccessToken(token)
}

/** Как [requireUser], но дополнительно требует роль admin (иначе 403 FORBIDDEN). */
private suspend fun ApplicationCall.requireAdmin(userService: UserService): UserRecord {
    val principal = principal<JWTPrincipal>()
    if (principal != null) {
        val isAdmin = "admin" in extractRolesFromJWTPrincipal(principal)
        if (!isAdmin) {
            throw ApiException(HttpStatusCode.Forbidden, "FORBIDDEN", "Admin role is required")
        }
        val userId = principal.payload.subject
            ?: throw ApiException(HttpStatusCode.Unauthorized, "UNAUTHORIZED", "Token subject is missing")
        return userService.userById(userId)
    }
    val user = requireUser(userService)
    if (!user.isAdmin) {
        throw ApiException(HttpStatusCode.Forbidden, "FORBIDDEN", "Admin role is required")
    }
    return user
}

/** Извлекает роли из claim'ов realm_access и resource_access токена Keycloak. */
internal fun extractRolesFromJWTPrincipal(principal: JWTPrincipal): Set<String> {
    val roles = mutableSetOf<String>()
    val realmAccess = principal.payload.getClaim("realm_access").asMap()
    if (realmAccess != null) {
        @Suppress("UNCHECKED_CAST")
        (realmAccess["roles"] as? List<String>)?.forEach { roles.add(it) }
    }
    val clientId = System.getenv("KEYCLOAK_CLIENT_ID") ?: "shopkmp-backend"
    val resourceAccess = principal.payload.getClaim("resource_access").asMap()
    if (resourceAccess != null) {
        @Suppress("UNCHECKED_CAST")
        val ownClient = resourceAccess[clientId] as? Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        (ownClient?.get("roles") as? List<String>)?.forEach { roles.add(it) }
    }
    return roles
}

private val webhookJson = Json { ignoreUnknownKeys = true }

private fun webhookSecret(appConfig: AppConfig? = null): String? =
    appConfig?.webhookSecret ?: AppConfig.fromEnvironment().webhookSecret

private val webhookMaxAgeSeconds = AppConstants.WEBHOOK_MAX_AGE_SECONDS

/**
 * Проверяет подлинность вебхука платёжного шлюза:
 * подпись HMAC-SHA256 от строки "timestamp:webhookId:body" секретом PAYMENT_WEBHOOK_SECRET.
 * Временная метка старше WEBHOOK_MAX_AGE_SECONDS отклоняется (защита от replay-атак),
 * подпись сравнивается за постоянное время. Возвращает webhookId для проверки идемпотентности.
 */
private suspend fun validateWebhookSignature(call: ApplicationCall, body: String, appConfig: AppConfig? = null): String {
    val secret = webhookSecret(appConfig)
        ?: throw ApiException(
            HttpStatusCode.InternalServerError,
            "WEBHOOK_NOT_CONFIGURED",
            "PAYMENT_WEBHOOK_SECRET is required",
        )
    val timestamp = call.request.headers["X-Webhook-Timestamp"]?.toLongOrNull()
        ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_SIGNATURE", "X-Webhook-Timestamp is required")
    val webhookId = call.request.headers["X-Webhook-Id"]
        ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_SIGNATURE", "X-Webhook-Id is required")
    val now = Instant.now().epochSecond
    if (kotlin.math.abs(now - timestamp) > webhookMaxAgeSeconds) {
        throw ApiException(HttpStatusCode.Unauthorized, "INVALID_SIGNATURE", "Webhook timestamp is too old")
    }
    val signedPayload = "$timestamp:$webhookId:$body"
    val provided = call.request.headers["X-Webhook-Signature"]
        ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_SIGNATURE", "Webhook signature is required")
    val expected = hmacSha256Hex(secret, signedPayload)
    if (!MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), provided.trim().toByteArray(Charsets.UTF_8))) {
        throw ApiException(HttpStatusCode.Unauthorized, "INVALID_SIGNATURE", "Webhook signature is invalid")
    }
    return webhookId
}

/** Вычисляет HMAC-SHA256 от переданного тела с заданным секретом и возвращает hex-строку. */
private fun hmacSha256Hex(secret: String, body: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
    return mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** Сохраняет файл аватара в каталог uploads/users/<userId>. */
private fun saveAvatar(userId: String, fileName: String, data: ByteArray?) {
    if (data == null) return
    val baseDir = System.getenv("UPLOADS_DIR")?.let { java.nio.file.Path.of(it) }
        ?: java.nio.file.Path.of("uploads")
    val userDir = baseDir.resolve("users").resolve(userId)
    java.nio.file.Files.createDirectories(userDir)
    java.nio.file.Files.write(userDir.resolve(fileName), data)
}

/** Читает поток с ограничением размера; при превышении лимита — 413 FILE_TOO_LARGE. */
private fun readStreamWithLimit(input: InputStream, maxBytes: Int): ByteArray {
    val buffer = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    var total = 0
    var count: Int
    try {
        while (input.read(chunk).also { count = it } != -1) {
            total += count
            if (total > maxBytes) {
                throw ApiException(HttpStatusCode.PayloadTooLarge, "FILE_TOO_LARGE", "File exceeds 5 MB limit")
            }
            buffer.write(chunk, 0, count)
        }
    } finally {
        input.close()
    }
    return buffer.toByteArray()
}

// Магические байты (сигнатуры) поддерживаемых форматов изображений.
private val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val jpegSig = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
private val gif87a = byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x37, 0x61)
private val gif89a = byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61)
private val webpSig = byteArrayOf(0x52, 0x49, 0x46, 0x46)

/**
 * Определяет формат изображения по содержимому файла, а не по расширению
 * или заголовку Content-Type — их клиент может подделать.
 */
private fun detectImageFormat(bytes: ByteArray): String? {
    val head = bytes.take(12).toByteArray()
    if (head.size >= 8 && head.copyOfRange(0, 8).contentEquals(pngSig)) return "png"
    if (head.size >= 3 && head.copyOfRange(0, 3).contentEquals(jpegSig)) return "jpg"
    if (head.size >= 6 && (head.copyOfRange(0, 6).contentEquals(gif87a) || head.copyOfRange(0, 6).contentEquals(gif89a))) return "gif"
    if (head.size >= 4 && head.copyOfRange(0, 4).contentEquals(webpSig) && head.size >= 12 &&
        head.copyOfRange(8, 12).contentEquals(byteArrayOf(0x57, 0x45, 0x42, 0x50))) return "webp"
    return null
}
