package com.example.kursovikkmp.backend

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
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
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

internal fun Route.authRoutes(store: ShopStore) {
    route("/auth") {
        get("/session") {
            val user = call.requireUser(store)
            val deviceId = call.request.queryParameters["deviceId"]
            call.respond(store.sessionResponse(user.id, deviceId))
        }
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

internal fun Route.userRoutes(store: ShopStore) {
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

internal fun Route.categoryRoutes(store: ShopStore) {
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

internal fun Route.productRoutes(store: ShopStore) {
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

internal fun Route.cartRoutes(store: ShopStore) {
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

internal fun Route.orderRoutes(store: ShopStore) {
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

internal fun Route.addressRoutes(store: ShopStore) {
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

internal fun Route.paymentRoutes(store: ShopStore) {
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
            val body = call.receiveText()
            verifyWebhookSignature(call, body)
            store.paymentWebhook(webhookJson.decodeFromString(body))
            call.respondWithStatus(HttpStatusCode.NoContent)
        }
        post("/{id}/refund") {
            call.requireAdmin(store)
            call.respond(store.refundPayment(call.requiredPath("id")))
        }
    }
}

internal fun Route.reviewRoutes(store: ShopStore) {
    delete("/reviews/{id}") {
        val user = call.requireUser(store)
        store.deleteReview(user, call.requiredPath("id"))
        call.respondWithStatus(HttpStatusCode.NoContent)
    }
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
    // Роль admin берётся только из подтверждённого токена, а не из клиентского заголовка.
    if (!user.isAdmin) {
        throw ApiException(HttpStatusCode.Forbidden, "FORBIDDEN", "Admin role is required")
    }
    return user
}

private val webhookJson = Json { ignoreUnknownKeys = true }

private val webhookSecret: String? = System.getenv("PAYMENT_WEBHOOK_SECRET")?.takeIf { it.isNotBlank() }
private val appEnv: String = (System.getenv("APP_ENV") ?: "local").trim().lowercase()

// Callback платёжного шлюза подписывается HMAC-SHA256 от тела запроса.
// В non-local окружении секрет обязателен — без него проверка не пропускается.
// Только в local-режиме допускается пропуск для демонстрации.
private fun verifyWebhookSignature(call: ApplicationCall, body: String) {
    val secret = webhookSecret
    if (secret == null) {
        if (appEnv != "local") {
            throw ApiException(
                HttpStatusCode.InternalServerError,
                "WEBHOOK_NOT_CONFIGURED",
                "PAYMENT_WEBHOOK_SECRET is required in non-local environment",
            )
        }
        return
    }
    val provided = call.request.headers["X-Webhook-Signature"]
        ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_SIGNATURE", "Webhook signature is required")
    val expected = hmacSha256Hex(secret, body)
    if (!MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), provided.trim().toByteArray(Charsets.UTF_8))) {
        throw ApiException(HttpStatusCode.Unauthorized, "INVALID_SIGNATURE", "Webhook signature is invalid")
    }
}

private fun hmacSha256Hex(secret: String, body: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
    return mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
