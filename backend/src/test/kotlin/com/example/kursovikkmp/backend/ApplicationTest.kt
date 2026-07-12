package com.example.kursovikkmp.backend

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Интеграционные тесты всего backend API интернет-магазина.
 *
 * Проверяют полный сквозной сценарий: регистрация, аутентификация (пароль + PIN),
 * работа с корзиной (включая идемпотентность), создание заказов, оплата картой и
 * наложенным платежом, вебхуки платёжного шлюза, изменение статусов заказов
 * администратором, отмена заказов с возвратом товара на склад и рефандом,
 * загрузка и валидация аватаров, отзывы к товарам, а также защиту от
 * SQL-инъекций и проверку прав доступа.
 */
class ApplicationTest {
    private val json = Json { ignoreUnknownKeys = true }

    @BeforeTest
    fun setUp() {
        System.setProperty("shopkmp.auth.backend", "local")
        System.setProperty("shopkmp.test", "true")
    }

    @AfterTest
    fun tearDown() {
        System.clearProperty("shopkmp.auth.backend")
        System.clearProperty("shopkmp.admin.emails")
        System.clearProperty("shopkmp.test")
    }

    /** Проверяет, что публичные эндпоинты (health, категории, товары, изображения) отдают предзаполненные данные. */
    @Test
    fun publicCatalogEndpointsReturnSeededData() = testApplication {
        application { module() }

        val health = client.get("/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertEquals("UP", health.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val healthReady = client.get("/health/ready")
        assertEquals(HttpStatusCode.OK, healthReady.status)
        assertEquals("UP", healthReady.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
        assertEquals("UP", healthReady.bodyJson().jsonObject["checks"]?.jsonObject?.get("db")?.jsonPrimitive?.content)

        val categories = client.get("/api/v1/categories")
        assertEquals(HttpStatusCode.OK, categories.status)
        assertTrue(categories.bodyJson().jsonArray.isNotEmpty())

        val products = client.get("/api/v1/products/popular?limit=2")
        assertEquals(HttpStatusCode.OK, products.status)
        assertEquals(2, products.bodyJson().jsonArray.size)
        val imageUrl = products.bodyJson().jsonArray.first().jsonObject["imageUrls"]?.jsonArray?.first()?.jsonPrimitive?.content
        assertEquals(true, imageUrl?.startsWith("/images/products/"))

        val productImage = client.get("/images/products/headphones.jpg")
        assertEquals(HttpStatusCode.OK, productImage.status)
        assertEquals(ContentType.Image.PNG.toString(), productImage.headers[HttpHeaders.ContentType]?.substringBefore(";"))
    }

    /** Проверяет, что запрос несуществующего изображения товара возвращает 404. */
    @Test
    fun unknownProductImageReturns404() = testApplication {
        application { module() }

        val nonexistent = client.get("/images/products/nonexistent-product.png")
        assertEquals(HttpStatusCode.NotFound, nonexistent.status)
    }

    /** Проверяет полный пользовательский сценарий: регистрация → PIN-аутентификация → добавление адреса → корзина → заказ → подтверждение оплаты. */
    @Test
    fun userCanRegisterUsePinCreateOrderAndConfirmPayment() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """
                {
                  "email": "buyer@example.com",
                  "password": "S3cret!pass",
                  "fullName": "Ivan Petrov",
                  "phone": "+79130000000"
                }
            """.trimIndent(),
        )
        assertEquals(HttpStatusCode.Created, register.status)
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val me = client.get("/api/v1/users/me") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.OK, me.status)
        assertEquals("buyer@example.com", me.bodyJson().jsonObject["email"]?.jsonPrimitive?.content)

        val pin = client.postJson(
            "/api/v1/auth/pin",
            """{"deviceId":"11111111-1111-1111-1111-111111111110","deviceName":"Pixel 8","pin":"4821"}""",
            accessToken,
        )
        assertEquals(HttpStatusCode.Created, pin.status)

        val pinLogin = client.postJson(
            "/api/v1/auth/pin/login",
            """{"deviceId":"11111111-1111-1111-1111-111111111110","pin":"4821"}""",
        )
        assertEquals(HttpStatusCode.OK, pinLogin.status)
        val pinAccessToken = pinLogin.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(pinAccessToken)

        val address = client.postJson(
            "/api/v1/addresses",
            """{"city":"Novosibirsk","street":"Krasny prospekt","house":"1","apartment":"42"}""",
            pinAccessToken,
        )
        assertEquals(HttpStatusCode.Created, address.status)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
        val cart = client.postJson(
            "/api/v1/cart/items",
            """{"productId":"$productId","quantity":2}""",
            pinAccessToken,
        )
        assertEquals(HttpStatusCode.OK, cart.status)
        assertEquals("9980", cart.bodyJson().jsonObject["totalAmount"]?.jsonPrimitive?.content)

        val order = client.postJson(
            "/api/v1/orders",
            """{"deliveryAddressId":"$addressId","paymentMethod":"CARD","comment":"Call before delivery"}""",
            pinAccessToken,
        )
        assertEquals(HttpStatusCode.Created, order.status)
        val orderBody = order.bodyJson()
        val paymentId = orderBody.jsonObject["paymentId"]?.jsonPrimitive?.content
        assertNotNull(paymentId)
        assertEquals("CREATED", orderBody.jsonObject["status"]?.jsonPrimitive?.content)

        val payment = client.post("/api/v1/payments/$paymentId/confirm") {
            bearerAuth(pinAccessToken)
        }
        assertEquals(HttpStatusCode.OK, payment.status)
        assertEquals("AUTHORIZED", payment.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
    }

    /** Проверяет, что повторное добавление того же товара в корзину суммирует количество, а не создаёт дубликат. */
    @Test
    fun addingSameProductToCartTwiceSumsQuantity() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"cartdup@example.com","password":"S3cret!pass","fullName":"Cart Dup","phone":"+79130000303"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
        val first = client.postJson(
            "/api/v1/cart/items",
            """{"productId":"$productId","quantity":1}""",
            accessToken,
        )
        assertEquals(HttpStatusCode.OK, first.status)

        val second = client.postJson(
            "/api/v1/cart/items",
            """{"productId":"$productId","quantity":2}""",
            accessToken,
        )
        assertEquals(HttpStatusCode.OK, second.status)
        val items = second.bodyJson().jsonObject["items"]?.jsonArray
        assertNotNull(items)
        assertEquals(1, items.size)
        assertEquals(3, items[0].jsonObject["quantity"]?.jsonPrimitive?.content?.toInt())
    }

    /** Проверяет идемпотентность корзины: повторный запрос с тем же Idempotency-Key возвращает идентичный результат и не изменяет количество. */
    @Test
    fun cartIdempotencyKeyReplaysSameResult() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"idemcart@example.com","password":"S3cret!pass","fullName":"Idem Cart","phone":"+79130000999"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
        val idempotencyKey = "cart-idem-key-${kotlin.random.Random.nextInt()}"

        val first = client.post("/api/v1/cart/items") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
            header("Idempotency-Key", idempotencyKey)
            setBody("""{"productId":"$productId","quantity":1}""")
        }
        assertEquals(HttpStatusCode.OK, first.status)
        val firstBody = first.bodyAsText()

        val second = client.post("/api/v1/cart/items") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
            header("Idempotency-Key", idempotencyKey)
            setBody("""{"productId":"$productId","quantity":1}""")
        }
        assertEquals(HttpStatusCode.OK, second.status)
        assertEquals(firstBody, second.bodyAsText())

        val cart = client.get("/api/v1/cart") {
            bearerAuth(accessToken)
        }
        val items = cart.bodyJson().jsonObject["items"]?.jsonArray
        assertNotNull(items)
        assertEquals(1, items.size)
        assertEquals(1, items[0].jsonObject["quantity"]?.jsonPrimitive?.content?.toInt())
    }

    /** Проверяет, что заказ использует скидочную цену товара как priceSnapshot, а не полную цену. */
    @Test
    fun orderUsesDiscountPriceFromForUpdateSnapshot() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"discount@example.com","password":"S3cret!pass","fullName":"Discount User","phone":"+79130000304"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val address = client.postJson(
            "/api/v1/addresses",
            """{"city":"Moscow","street":"Tver","house":"1","apartment":"1"}""",
            accessToken,
        )
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        val discountProductId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa3"
        client.postJson(
            "/api/v1/cart/items",
            """{"productId":"$discountProductId","quantity":1}""",
            accessToken,
        )
        val cart = client.get("/api/v1/cart") { bearerAuth(accessToken) }
        assertEquals("3490", cart.bodyJson().jsonObject["totalAmount"]?.jsonPrimitive?.content)

        val order = client.postJson(
            "/api/v1/orders",
            """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""",
            accessToken,
        )
        assertEquals(HttpStatusCode.Created, order.status)
        val orderBody = order.bodyJson().jsonObject
        assertEquals("3490", orderBody["totalAmount"]?.jsonPrimitive?.content)
        val items = orderBody["items"]?.jsonArray
        assertNotNull(items)
        assertEquals(1, items.size)
        assertEquals("3490", items[0].jsonObject["priceSnapshot"]?.jsonPrimitive?.content)
    }

    /** Проверяет защиту эндпоинтов: неавторизованные запросы получают 401, не-админ не может менять склад, админ — может. */
    @Test
    fun protectedEndpointsRejectMissingBearerTokenAndAdminRoutesCheckRole() = testApplication {
        System.setProperty("shopkmp.admin.emails", "admin@example.com")
        application { module() }

        val unauthorized = client.get("/api/v1/cart")
        assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
        assertEquals("UNAUTHORIZED", unauthorized.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)

        val adminRegister = client.postJson(
            "/api/v1/auth/register",
            """
                {
                  "email": "admin@example.com",
                  "password": "S3cret!pass",
                  "fullName": "Admin User",
                  "phone": "+79130000001"
                }
            """.trimIndent(),
        )
        val adminToken = adminRegister.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(adminToken)

        val userRegister = client.postJson(
            "/api/v1/auth/register",
            """
                {
                  "email": "user@example.com",
                  "password": "S3cret!pass",
                  "fullName": "Regular User",
                  "phone": "+79130000002"
                }
            """.trimIndent(),
        )
        val userToken = userRegister.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(userToken)

        val forbiddenStock = client.patchJson(
            "/api/v1/products/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1/stock",
            """{"delta":-1}""",
            userToken,
        )
        assertEquals(HttpStatusCode.Forbidden, forbiddenStock.status)

        val stock = client.patchJson(
            "/api/v1/products/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1/stock",
            """{"delta":-1}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.OK, stock.status)
        assertEquals(17, stock.bodyJson().jsonObject["stock"]?.jsonPrimitive?.content?.toInt())
    }

    /** Проверяет, что повторная регистрация с уже занятым email возвращает 409 EMAIL_ALREADY_EXISTS. */
    @Test
    fun registrationDuplicateEmailReturns409() = testApplication {
        application { module() }

        client.postJson(
            "/api/v1/auth/register",
            """{"email":"dupe@example.com","password":"S3cret!pass1","fullName":"User One","phone":"+79130000100"}""",
        )
        val conflict = client.postJson(
            "/api/v1/auth/register",
            """{"email":"dupe@example.com","password":"S3cret!pass2","fullName":"User Two","phone":"+79130000200"}""",
        )
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals("EMAIL_ALREADY_EXISTS", conflict.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет валидацию подписи вебхуков платёжного шлюза: корректная подпись принимается, повтор — 409, неверная — 401. */
    @Test
    fun webhookSignatureValidation() = testApplication {
        System.setProperty("shopkmp.admin.emails", "admin@example.com")
        System.setProperty("PAYMENT_WEBHOOK_SECRET", "test_webhook_secret")
        try {
            application { module() }

            // Создаём пользователя, адрес, заказ и подтверждаем оплату
            val register = client.postJson(
                "/api/v1/auth/register",
                """{"email":"whuser@example.com","password":"S3cret!pass","fullName":"Webhook User","phone":"+79130000203"}""",
            )
            val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
            assertNotNull(accessToken)

            val address = client.postJson(
                "/api/v1/addresses",
                """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"1"}""",
                accessToken,
            )
            val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            assertNotNull(addressId)

            client.postJson(
                "/api/v1/cart/items",
                """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""",
                accessToken,
            )
            val order = client.postJson(
                "/api/v1/orders",
                """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""",
                accessToken,
            )
            val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
            assertNotNull(paymentId)

            client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(accessToken) }

            // Подготавливаем подписанный payload для вебхука
            val body = """{"paymentId":"$paymentId","status":"CAPTURED","transactionId":"tx-1"}"""
            val timestamp = Instant.now().epochSecond
            val webhookId = "wh-id-1"
            val signedPayload = "$timestamp:$webhookId:$body"
            val signature = hmacHex("test_webhook_secret", signedPayload)

            // Корректная подпись — 204 NoContent
            val valid = client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", webhookId)
                header("X-Webhook-Signature", signature)
                setBody(body)
            }
            assertEquals(HttpStatusCode.NoContent, valid.status)

            // Повторный вебхук с тем же id — 409 ALREADY_PROCESSED
            val replay = client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", webhookId)
                header("X-Webhook-Signature", signature)
                setBody(body)
            }
            assertEquals(HttpStatusCode.Conflict, replay.status)
            assertEquals("ALREADY_PROCESSED", replay.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)

            // Неверная подпись — 401 INVALID_SIGNATURE
            val wrongSig = client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", "wh-id-2")
                header("X-Webhook-Signature", "bad_signature")
                setBody(body)
            }
            assertEquals(HttpStatusCode.Unauthorized, wrongSig.status)
            assertEquals("INVALID_SIGNATURE", wrongSig.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
        } finally {
            System.clearProperty("PAYMENT_WEBHOOK_SECRET")
        }
        System.clearProperty("shopkmp.admin.emails")
    }

    /** Проверяет, что повторный вызов подтверждения оплаты возвращает 409 INVALID_PAYMENT_STATUS. */
    @Test
    fun repeatedConfirmReturns409() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"rc@example.com","password":"S3cret!pass","fullName":"Test User","phone":"+79130000210"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val address = client.postJson(
            "/api/v1/addresses",
            """{"city":"Kazan","street":"Baumana","house":"1","apartment":"1"}""",
            accessToken,
        )
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""", accessToken)
        val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)
        val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        assertNotNull(paymentId)

        val first = client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals("AUTHORIZED", first.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val second = client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.Conflict, second.status)
        assertEquals("INVALID_PAYMENT_STATUS", second.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что refund несуществующего платежа возвращает 404 PAYMENT_NOT_FOUND. */
    @Test
    fun refundNonExistentPaymentReturns404() = testApplication {
        System.setProperty("shopkmp.admin.emails", "admin404@example.com")
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"admin404@example.com","password":"S3cret!pass","fullName":"Admin","phone":"+79130000211"}""",
        )
        val adminToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(adminToken)

        val nonExistentId = "11111111-1111-1111-1111-111111111111"
        val refund = client.post("/api/v1/payments/$nonExistentId/refund") { bearerAuth(adminToken) }
        assertEquals(HttpStatusCode.NotFound, refund.status)
        assertEquals("PAYMENT_NOT_FOUND", refund.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
        System.clearProperty("shopkmp.admin.emails")
    }

    /** Проверяет, что refund платежа в статусе PENDING возвращает 409 INVALID_PAYMENT_STATUS. */
    @Test
    fun refundPendingPaymentReturns409() = testApplication {
        System.setProperty("shopkmp.admin.emails", "admin409@example.com")
        application { module() }
        val adminRegister = client.postJson(
            "/api/v1/auth/register",
            """{"email":"admin409@example.com","password":"S3cret!pass","fullName":"Admin","phone":"+79130000212"}""",
        )
        val adminToken = adminRegister.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(adminToken)

        val userRegister = client.postJson(
            "/api/v1/auth/register",
            """{"email":"user409@example.com","password":"S3cret!pass","fullName":"User","phone":"+79130000213"}""",
        )
        val userToken = userRegister.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(userToken)

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tver","house":"1","apartment":"1"}""", userToken)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""", userToken)
        val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", userToken)
        val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        assertNotNull(paymentId)

        val refund = client.post("/api/v1/payments/$paymentId/refund") { bearerAuth(adminToken) }
        assertEquals(HttpStatusCode.Conflict, refund.status)
        assertEquals("INVALID_PAYMENT_STATUS", refund.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
        System.clearProperty("shopkmp.admin.emails")
    }

    /** Проверяет, что вебхук на платёж в статусе PENDING (без confirm) возвращает 409 INVALID_PAYMENT_STATUS. */
    @Test
    fun webhookOnPendingPaymentReturns409() = testApplication {
        System.setProperty("PAYMENT_WEBHOOK_SECRET", "test_webhook_secret")
        try {
            application { module() }
            val register = client.postJson(
                "/api/v1/auth/register",
                """{"email":"whp@example.com","password":"S3cret!pass","fullName":"Test","phone":"+79130000214"}""",
            )
            val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
            assertNotNull(accessToken)

            val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tver","house":"1","apartment":"1"}""", accessToken)
            val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            assertNotNull(addressId)

            client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""", accessToken)
            val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)
            val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
            assertNotNull(paymentId)
            // Платёж не подтверждён — статус PENDING

            val body = """{"paymentId":"$paymentId","status":"CAPTURED","transactionId":"tx-whp"}"""
            val timestamp = Instant.now().epochSecond
            val webhookId = "wh-pending-test"
            val signedPayload = "$timestamp:$webhookId:$body"
            val signature = hmacHex("test_webhook_secret", signedPayload)

            val pending = client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", webhookId)
                header("X-Webhook-Signature", signature)
                setBody(body)
            }
            assertEquals(HttpStatusCode.Conflict, pending.status)
            assertEquals("INVALID_PAYMENT_STATUS", pending.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
        } finally {
            System.clearProperty("PAYMENT_WEBHOOK_SECRET")
        }
    }

    /** Проверяет, что вебхук на несуществующий платёж НЕ кеширует nonce — повторная попытка снова возвращает 404, а не 409. */
    @Test
    fun webhookRetryAfterNonExistentPaymentSucceeds() = testApplication {
        System.setProperty("PAYMENT_WEBHOOK_SECRET", "test_webhook_secret")
        try {
            application { module() }
            val nonExistentId = "22222222-2222-2222-2222-222222222222"
            val body = """{"paymentId":"$nonExistentId","status":"CAPTURED","transactionId":"tx-retry"}"""
            val timestamp = Instant.now().epochSecond
            val webhookId = "wh-retry-test"
            val signedPayload = "$timestamp:$webhookId:$body"
            val signature = hmacHex("test_webhook_secret", signedPayload)

            // First attempt — payment not found → 404
            val first = client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", webhookId)
                header("X-Webhook-Signature", signature)
                setBody(body)
            }
            assertEquals(HttpStatusCode.NotFound, first.status)
            assertEquals("PAYMENT_NOT_FOUND", first.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)

            // Second attempt with same webhookId should NOT return 409 ALREADY_PROCESSED
            // (nonce was removed on failure)
            val second = client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", webhookId)
                header("X-Webhook-Signature", signature)
                setBody(body)
            }
            assertEquals(HttpStatusCode.NotFound, second.status)
            assertEquals("PAYMENT_NOT_FOUND", second.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
        } finally {
            System.clearProperty("PAYMENT_WEBHOOK_SECRET")
        }
    }

    /** Проверяет, что обновление профиля с некорректным номером телефона возвращает 400 VALIDATION_ERROR. */
    @Test
    fun updateProfileRejectsInvalidPhone() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"phoneuser@example.com","password":"S3cret!pass","fullName":"Phone User","phone":"+79130000215"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val badPut = client.put("/api/v1/users/me") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
            setBody("""{"fullName":"Phone User","phone":"not-a-phone"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badPut.status)
        assertEquals("VALIDATION_ERROR", badPut.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет загрузку аватара через multipart: URL доступен владельцу, возвращает image/png, без авторизации — 401. */
    @Test
    fun avatarUploadReturnsWorkingUrl() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"av@example.com","password":"S3cret!pass","fullName":"Avatar User","phone":"+79130000300"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53,
            0xDE.toByte(), 0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41,
            0x54, 0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(),
            0xC0.toByte(), 0x00, 0x00, 0x00, 0x03, 0x00, 0x01, 0x6F,
            0x9D.toByte(), 0x4A, 0x57, 0x00, 0x00, 0x00, 0x00, 0x49,
            0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )

        val boundary = "testBoundary123"
        val body = buildMultipartBody(boundary, "file", "avatar.png", "image/png", pngBytes)
        val uploadResp = client.put("/api/v1/users/me/avatar") {
            bearerAuth(accessToken)
            contentType(ContentType.parse("multipart/form-data; boundary=$boundary"))
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, uploadResp.status)
        val avatarUrl = uploadResp.bodyJson().jsonObject["avatarUrl"]?.jsonPrimitive?.content
        assertNotNull(avatarUrl)
        assertTrue(avatarUrl.startsWith("/uploads/users/"))
        assertTrue(avatarUrl.endsWith(".png"))

        val fetch = client.get(avatarUrl) {
            bearerAuth(accessToken)
        }
        assertEquals(HttpStatusCode.OK, fetch.status)
        assertTrue(fetch.headers[HttpHeaders.ContentType]?.contains("image/png") == true)

        val fetchNoAuth = client.get(avatarUrl)
        assertEquals(HttpStatusCode.Unauthorized, fetchNoAuth.status)
    }

    /** Проверяет, что загрузка не-изображения как аватара возвращает 415 INVALID_FILE_TYPE. */
    @Test
    fun avatarUploadRejectsInvalidImageFormat() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"avinvalid@example.com","password":"S3cret!pass","fullName":"Invalid Avatar","phone":"+79130000302"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val nonImageBytes = "this is not an image file at all".encodeToByteArray()
        val boundary = "testBoundary789"
        val body = buildMultipartBody(boundary, "file", "notimage.png", "image/png", nonImageBytes)
        val uploadResp = client.put("/api/v1/users/me/avatar") {
            bearerAuth(accessToken)
            contentType(ContentType.parse("multipart/form-data; boundary=$boundary"))
            setBody(body)
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, uploadResp.status)
        assertEquals("INVALID_FILE_TYPE", uploadResp.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что загрузка слишком большого файла (>5MB) как аватара возвращает 413 PayloadTooLarge. */
    @Test
    fun avatarUploadRejectsLargeFile() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"avbig@example.com","password":"S3cret!pass","fullName":"Big Avatar","phone":"+79130000301"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val largeBytes = ByteArray(6 * 1024 * 1024) { 0 }
        val boundary = "testBoundary456"
        val body = buildMultipartBody(boundary, "file", "large.png", "image/png", largeBytes)
        val uploadResp = client.put("/api/v1/users/me/avatar") {
            bearerAuth(accessToken)
            contentType(ContentType.parse("multipart/form-data; boundary=$boundary"))
            setBody(body)
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, uploadResp.status)
    }

    /** Проверяет полный жизненный цикл заказа: оплата → вебхук → смена статусов админом (ASSEMBLING → DELIVERING → COMPLETED) → отзыв. */
    @Test
    fun orderStatusTransitionAndReviewFlow() = testApplication {
        System.setProperty("shopkmp.admin.emails", "orderadmin@example.com")
        System.setProperty("PAYMENT_WEBHOOK_SECRET", "test_webhook_secret")
        try {
            application { module() }

            val adminRegister = client.postJson(
                "/api/v1/auth/register",
                """{"email":"orderadmin@example.com","password":"S3cret!pass","fullName":"Admin","phone":"+79130000901"}""",
            )
            val adminToken = adminRegister.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
            assertNotNull(adminToken)

            val userRegister = client.postJson(
                "/api/v1/auth/register",
                """{"email":"reviewer101@example.com","password":"S3cret!pass","fullName":"Reviewer","phone":"+79130000902"}""",
            )
            val userToken = userRegister.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
            assertNotNull(userToken)

            val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tver","house":"1","apartment":"1"}""", userToken)
            val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            assertNotNull(addressId)

            // Создаём заказ, подтверждаем оплату, отправляем вебхук CAPTURED
            val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
            client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", userToken)
            val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", userToken)
            val orderId = order.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
            assertNotNull(orderId)
            assertNotNull(paymentId)

            // Подтверждение оплаты → AUTHORIZED
            client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(userToken) }

            // Вебхук от платёжного шлюза → CAPTURED → статус заказа PAID
            val webhookBody = """{"paymentId":"$paymentId","status":"CAPTURED","transactionId":"tx-review"}"""
            val timestamp = Instant.now().epochSecond
            val webhookId = "wh-review-test"
            val signedPayload = "$timestamp:$webhookId:$webhookBody"
            val signature = hmacHex("test_webhook_secret", signedPayload)
            val wh = client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", webhookId)
                header("X-Webhook-Signature", signature)
                setBody(webhookBody)
            }
            assertEquals(HttpStatusCode.NoContent, wh.status)

            val orderAfterPaid = client.get("/api/v1/orders/$orderId") { bearerAuth(userToken) }
            assertEquals("PAID", orderAfterPaid.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

            // Не-админ не может менять статус заказа
            val nonAdminTransition = client.postJson("/api/v1/orders/$orderId/status", """{"status":"ASSEMBLING"}""", userToken)
            assertEquals(HttpStatusCode.Forbidden, nonAdminTransition.status)

            // Админ переводит заказ: PAID → ASSEMBLING
            val transition1 = client.postJson("/api/v1/orders/$orderId/status", """{"status":"ASSEMBLING"}""", adminToken)
            assertEquals(HttpStatusCode.OK, transition1.status)
            assertEquals("ASSEMBLING", transition1.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

            // Пропуск статуса (ASSEMBLING → COMPLETED, минуя DELIVERING) запрещён
            val invalidTransition = client.postJson("/api/v1/orders/$orderId/status", """{"status":"COMPLETED"}""", adminToken)
            assertEquals(HttpStatusCode.Conflict, invalidTransition.status)
            assertEquals("INVALID_STATUS_TRANSITION", invalidTransition.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)

            // ASSEMBLING → DELIVERING
            val transition2 = client.postJson("/api/v1/orders/$orderId/status", """{"status":"DELIVERING"}""", adminToken)
            assertEquals(HttpStatusCode.OK, transition2.status)

            // DELIVERING → COMPLETED
            val transition3 = client.postJson("/api/v1/orders/$orderId/status", """{"status":"COMPLETED"}""", adminToken)
            assertEquals(HttpStatusCode.OK, transition3.status)
            assertEquals("COMPLETED", transition3.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

            // Несуществующий заказ → 404
            val nonExistent = client.postJson("/api/v1/orders/99999999-9999-9999-9999-999999999999/status", """{"status":"ASSEMBLING"}""", adminToken)
            assertEquals(HttpStatusCode.NotFound, nonExistent.status)

            // Пользователь оставляет отзыв после получения заказа
            val review = client.postJson("/api/v1/products/$productId/reviews", """{"rating":5,"text":"Great product!"}""", userToken)
            assertEquals(HttpStatusCode.Created, review.status)
            assertEquals(5, review.bodyJson().jsonObject["rating"]?.jsonPrimitive?.content?.toInt())
        } finally {
            System.clearProperty("shopkmp.admin.emails")
            System.clearProperty("PAYMENT_WEBHOOK_SECRET")
        }
    }

    /** Проверяет, что слабые пароли (короткие, только буквы, только цифры, словарные) отклоняются с 400 VALIDATION_ERROR. */
    @Test
    fun passwordValidationRejectsWeakPasswords() = testApplication {
        application { module() }

        val tooShort = client.postJson(
            "/api/v1/auth/register",
            """{"email":"short@example.com","password":"Ab1","fullName":"Short","phone":"+79130000910"}""",
        )
        assertEquals(HttpStatusCode.BadRequest, tooShort.status)
        assertEquals("VALIDATION_ERROR", tooShort.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)

        val onlyLetters = client.postJson(
            "/api/v1/auth/register",
            """{"email":"letters@example.com","password":"OnlyLetters","fullName":"Letters","phone":"+79130000911"}""",
        )
        assertEquals(HttpStatusCode.BadRequest, onlyLetters.status)

        val onlyDigits = client.postJson(
            "/api/v1/auth/register",
            """{"email":"digits@example.com","password":"12345678","fullName":"Digits","phone":"+79130000912"}""",
        )
        assertEquals(HttpStatusCode.BadRequest, onlyDigits.status)

        val common = client.postJson(
            "/api/v1/auth/register",
            """{"email":"common@example.com","password":"password","fullName":"Common","phone":"+79130000913"}""",
        )
        assertEquals(HttpStatusCode.BadRequest, common.status)

        val valid = client.postJson(
            "/api/v1/auth/register",
            """{"email":"validpw@example.com","password":"S3cret!pass","fullName":"Valid","phone":"+79130000914"}""",
        )
        assertEquals(HttpStatusCode.Created, valid.status)
    }

    /** Проверяет жизненный цикл рейтинга товара: создание отзыва обновляет рейтинг, удаление — сбрасывает в null. */
    @Test
    fun ratingIsNullWhenNoReviewsAndUpdatesOnDelete() = testApplication {
        System.setProperty("shopkmp.admin.emails", "ratingadmin@example.com")
        System.setProperty("PAYMENT_WEBHOOK_SECRET", "test_webhook_secret")
        try {
            application { module() }

            val adminRegister = client.postJson(
                "/api/v1/auth/register",
                """{"email":"ratingadmin@example.com","password":"S3cret!pass","fullName":"Admin","phone":"+79130000920"}""",
            )
            val adminToken = adminRegister.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
            assertNotNull(adminToken)

            val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa5"
            val product = client.get("/api/v1/products/$productId")
            assertEquals(HttpStatusCode.OK, product.status)
            assertEquals(true, product.bodyJson().jsonObject["rating"]?.jsonPrimitive?.content != null)

            // Создаём пользователя, оформляем заказ и завершаем его
            val reviewerRegister = client.postJson(
                "/api/v1/auth/register",
                """{"email":"raterating@example.com","password":"S3cret!pass","fullName":"Rater","phone":"+79130000921"}""",
            )
            val reviewerToken = reviewerRegister.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
            assertNotNull(reviewerToken)

            val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tver","house":"1","apartment":"1"}""", reviewerToken)
            val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            assertNotNull(addressId)

            client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", reviewerToken)
            val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", reviewerToken)
            val orderId = order.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
            assertNotNull(orderId)
            assertNotNull(paymentId)

            client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(reviewerToken) }
            val webhookBody = """{"paymentId":"$paymentId","status":"CAPTURED","transactionId":"tx-rating"}"""
            val timestamp = Instant.now().epochSecond
            val signedPayload = "$timestamp:wh-rating:$webhookBody"
            client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", "wh-rating")
                header("X-Webhook-Signature", hmacHex("test_webhook_secret", signedPayload))
                setBody(webhookBody)
            }
            client.postJson("/api/v1/orders/$orderId/status", """{"status":"ASSEMBLING"}""", adminToken)
            client.postJson("/api/v1/orders/$orderId/status", """{"status":"DELIVERING"}""", adminToken)
            client.postJson("/api/v1/orders/$orderId/status", """{"status":"COMPLETED"}""", adminToken)

            // Создаём отзыв — рейтинг товара должен стать числовым
            val reviewResp = client.postJson("/api/v1/products/$productId/reviews", """{"rating":5,"text":"Nice"}""", reviewerToken)
            assertEquals(HttpStatusCode.Created, reviewResp.status)
            val reviewId = reviewResp.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            assertNotNull(reviewId)

            val afterCreate = client.get("/api/v1/products/$productId")
            val ratingAfter = afterCreate.bodyJson().jsonObject["rating"]?.jsonPrimitive?.content
            assertTrue(ratingAfter != null && ratingAfter.toDoubleOrNull() != null)

            // Удаляем отзыв — рейтинг должен сброситься в null
            val deleteResp = client.delete("/api/v1/reviews/$reviewId") { bearerAuth(reviewerToken) }
            assertEquals(HttpStatusCode.NoContent, deleteResp.status)

            val afterDelete = client.get("/api/v1/products/$productId")
            val ratingJson = afterDelete.bodyJson().jsonObject["rating"]
            assertTrue(ratingJson == null || ratingJson.jsonPrimitive.content == "null")
        } finally {
            System.clearProperty("shopkmp.admin.emails")
            System.clearProperty("PAYMENT_WEBHOOK_SECRET")
        }
    }

    /** Собирает multipart/form-data тело запроса из заголовка, данных и футера с указанным boundary. */
    private fun buildMultipartBody(boundary: String, fieldName: String, fileName: String, contentType: String, data: ByteArray): ByteArray {
        val sb = StringBuilder()
        sb.append("--$boundary\r\n")
        sb.append("Content-Disposition: form-data; name=\"$fieldName\"; filename=\"$fileName\"\r\n")
        sb.append("Content-Type: $contentType\r\n\r\n")
        val header = sb.toString().toByteArray(Charsets.UTF_8)
        val footer = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val result = ByteArray(header.size + data.size + footer.size)
        header.copyInto(result)
        data.copyInto(result, header.size)
        footer.copyInto(result, header.size + data.size)
        return result
    }

    /** Выполняет HTTP POST с JSON-телом и опциональным Bearer-токеном. */
    private suspend fun io.ktor.client.HttpClient.postJson(
        path: String,
        body: String,
        bearerToken: String? = null,
    ) = post(path) {
        contentType(ContentType.Application.Json)
        bearerToken?.let { bearerAuth(it) }
        setBody(body)
    }

    /** Выполняет HTTP PATCH с JSON-телом и обязательным Bearer-токеном. */
    private suspend fun io.ktor.client.HttpClient.patchJson(
        path: String,
        body: String,
        bearerToken: String,
    ) = patch(path) {
        contentType(ContentType.Application.Json)
        bearerAuth(bearerToken)
        setBody(body)
    }

    /** Парсит тело HTTP-ответа как JSON-элемент. */
    private suspend fun io.ktor.client.statement.HttpResponse.bodyJson() =
        json.parseToJsonElement(bodyAsText())

    /** Проверяет сценарий наложенного платежа: confirm → CAPTURED → PAID → отмена → CANCELLED + REFUNDED. */
    @Test
    fun onDeliveryOrderReachesPaidOnConfirmAndCanBeCancelled() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"cod@example.com","password":"S3cret!pass","fullName":"COD User","phone":"+79130000500"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val address = client.postJson(
            "/api/v1/addresses",
            """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"1"}""",
            accessToken,
        )
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""", accessToken)
        val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"ON_DELIVERY"}""", accessToken)
        assertEquals(HttpStatusCode.Created, order.status)
        val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        val orderId = order.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(paymentId)
        assertNotNull(orderId)

        val confirm = client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.OK, confirm.status)
        assertEquals("CAPTURED", confirm.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
        assertEquals(null, confirm.bodyJson().jsonObject["paymentUrl"]?.jsonPrimitive?.content)

        val getOrder = client.get("/api/v1/orders/$orderId") { bearerAuth(accessToken) }
        assertEquals("PAID", getOrder.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val cancel = client.post("/api/v1/orders/$orderId/cancel") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.OK, cancel.status)
        assertEquals("CANCELLED", cancel.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val payment = client.get("/api/v1/payments/$paymentId") { bearerAuth(accessToken) }
        assertEquals("REFUNDED", payment.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
    }

    /** Проверяет, что установка аватара по JSON с внешним URL (https://...) отклоняется с INVALID_AVATAR_URL. */
    @Test
    fun avatarJsonUrlRejectsExternalUrl() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"avjson1@example.com","password":"S3cret!pass","fullName":"Av Json1","phone":"+79130000600"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val resp = client.put("/api/v1/users/me/avatar") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
            setBody("""{"avatarUrl":"https://evil.com/x.png"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertEquals("INVALID_AVATAR_URL", resp.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что установка аватара по JSON с path traversal (/../) отклоняется с INVALID_AVATAR_URL. */
    @Test
    fun avatarJsonUrlRejectsTraversal() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"avjson2@example.com","password":"S3cret!pass","fullName":"Av Json2","phone":"+79130000601"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val resp = client.put("/api/v1/users/me/avatar") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
            setBody("""{"avatarUrl":"/uploads/../etc/passwd"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertEquals("INVALID_AVATAR_URL", resp.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что установка аватара по JSON с javascript: URL отклоняется. */
    @Test
    fun avatarJsonUrlRejectsJavascriptScheme() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"avjson3@example.com","password":"S3cret!pass","fullName":"Av Json3","phone":"+79130000602"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val resp = client.put("/api/v1/users/me/avatar") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
            setBody("""{"avatarUrl":"javascript:alert(1)"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
    }

    /** Проверяет, что установка аватара по JSON с относительным путём /uploads/users/{userId}/... принимается. */
    @Test
    fun avatarJsonUrlAcceptsRelativeUploads() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"avjson4@example.com","password":"S3cret!pass","fullName":"Av Json4","phone":"+79130000603"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val me = client.get("/api/v1/users/me") { bearerAuth(accessToken) }
        val userId = me.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(userId)

        val resp = client.put("/api/v1/users/me/avatar") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
            setBody("""{"avatarUrl":"/uploads/users/$userId/avatar.png"}""")
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals("/uploads/users/$userId/avatar.png", resp.bodyJson().jsonObject["avatarUrl"]?.jsonPrimitive?.content)
    }

    /** Проверяет, что повторное создание заказа (без пополнения корзины) возвращает 400 CART_IS_EMPTY. */
    @Test
    fun secondCreateOrderReturnsCartIsEmpty() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"m2order@example.com","password":"S3cret!pass","fullName":"M2 Order","phone":"+79130000700"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"1"}""", accessToken)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""", accessToken)
        val order1 = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)
        assertEquals(HttpStatusCode.Created, order1.status)

        val order2 = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)
        assertEquals(HttpStatusCode.BadRequest, order2.status)
        assertEquals("CART_IS_EMPTY", order2.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что priceSnapshot в корзине сохраняется при изменении количества товара. */
    @Test
    fun cartPreservesPriceSnapshot() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"l4cart@example.com","password":"S3cret!pass","fullName":"L4 Cart","phone":"+79130000701"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa3"
        val first = client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", accessToken)
        assertEquals(HttpStatusCode.OK, first.status)
        val snapshot1 = first.bodyJson().jsonObject["items"]?.jsonArray?.first()?.jsonObject?.get("priceSnapshot")?.jsonPrimitive?.content
        assertEquals("3490", snapshot1)

        val updated = client.patch("/api/v1/cart/items/$productId") {
            contentType(ContentType.Application.Json)
            bearerAuth(accessToken)
            setBody("""{"quantity":2}""")
        }
        assertEquals(HttpStatusCode.OK, updated.status)
        val snapshot2 = updated.bodyJson().jsonObject["items"]?.jsonArray?.first()?.jsonObject?.get("priceSnapshot")?.jsonPrimitive?.content
        assertEquals("3490", snapshot2)
    }

    /** Проверяет, что Passwords.hash использует Argon2id (выход без двоеточия, verify работает). */
    @Test
    fun passwordHashIsArgon2id() {
        val hash = Passwords.hash("S3cret!pass")
        assertTrue(!hash.contains(":"))
        assertTrue(Passwords.verify("S3cret!pass", hash))
        assertTrue(!Passwords.verify("WrongPass1", hash))
    }

    /** Проверяет обратную совместимость Passwords.verify с устаревшими PBKDF2-хешами (формат salt:hash). */
    @Test
    fun passwordVerifyBackwardCompatPbkdf2() {
        val salt = java.security.SecureRandom().run {
            val s = ByteArray(16)
            nextBytes(s)
            s
        }
        val spec = PBEKeySpec("Leg@cyPW1!".toCharArray(), salt, 120_000, 256)
        val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val saltB64 = java.util.Base64.getEncoder().encodeToString(salt)
        val hashB64 = java.util.Base64.getEncoder().encodeToString(hash)
        val legacyPbkdf = "$saltB64:$hashB64"

        assertTrue(Passwords.verify("Leg@cyPW1!", legacyPbkdf))
        assertTrue(!Passwords.verify("WrongPW01", legacyPbkdf))
    }

    /** Проверяет, что confirm оплаты картой переводит платёж в AUTHORIZED, заказ остаётся CREATED, и возвращается paymentUrl. */
    @Test
    fun cardConfirmPaymentSetsAuthorizedAndOrderStaysCreated() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"card@example.com","password":"S3cret!pass","fullName":"Card User","phone":"+79130000800"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Arbat","house":"5","apartment":"10"}""", accessToken)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""", accessToken)
        val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)
        assertEquals(HttpStatusCode.Created, order.status)
        val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        val orderId = order.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(paymentId)
        assertNotNull(orderId)

        val confirm = client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.OK, confirm.status)
        assertEquals("AUTHORIZED", confirm.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
        assertNotNull(confirm.bodyJson().jsonObject["paymentUrl"]?.jsonPrimitive?.content)

        val getOrder = client.get("/api/v1/orders/$orderId") { bearerAuth(accessToken) }
        assertEquals("CREATED", getOrder.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val getPayment = client.get("/api/v1/payments/$paymentId") { bearerAuth(accessToken) }
        assertEquals("AUTHORIZED", getPayment.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
    }

    /** Проверяет, что повторный confirm уже AUTHORIZED платежа возвращает 409 INVALID_PAYMENT_STATUS. */
    @Test
    fun confirmPaymentOnAlreadyAuthorizedReturns409() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"card2@example.com","password":"S3cret!pass","fullName":"Card2 User","phone":"+79130000801"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Arbat","house":"6","apartment":"11"}""", accessToken)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""", accessToken)
        val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)
        val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        assertNotNull(paymentId)

        client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(accessToken) }
        val confirm2 = client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.Conflict, confirm2.status)
        assertEquals("INVALID_PAYMENT_STATUS", confirm2.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что добавление в корзину количества, превышающего остаток, возвращает 409 OUT_OF_STOCK. */
    @Test
    fun addCartItemExceedingStockReturns409() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"cartstock@example.com","password":"S3cret!pass","fullName":"CartStock","phone":"+79130000802"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val resp = client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":100000}""", accessToken)
        assertEquals(HttpStatusCode.Conflict, resp.status)
        assertEquals("OUT_OF_STOCK", resp.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что добавление в корзину несуществующего товара возвращает 404 PRODUCT_NOT_FOUND. */
    @Test
    fun addCartItemNonExistentProductReturns404() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"cartmissing@example.com","password":"S3cret!pass","fullName":"CartMissing","phone":"+79130000803"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val nonExistentProductId = "ffffffff-ffff-ffff-ffff-ffffffffffff"
        val resp = client.postJson("/api/v1/cart/items", """{"productId":"$nonExistentProductId","quantity":1}""", accessToken)
        assertEquals(HttpStatusCode.NotFound, resp.status)
        assertEquals("PRODUCT_NOT_FOUND", resp.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что удаление адреса, используемого активным заказом, возвращает 409 ADDRESS_IN_USE. */
    @Test
    fun deleteAddressUsedByActiveOrderReturns409() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"addrinuse@example.com","password":"S3cret!pass","fullName":"AddrInUse","phone":"+79130000804"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Pushkina","house":"10","apartment":"5"}""", accessToken)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""", accessToken)
        client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)

        val delete = client.delete("/api/v1/addresses/$addressId") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.Conflict, delete.status)
        assertEquals("ADDRESS_IN_USE", delete.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что чужой пользователь не может получить доступ к адресу (PUT/DELETE возвращают 404 ADDRESS_NOT_FOUND). */
    @Test
    fun foreignUserPutDeleteAddressReturns404() = testApplication {
        application { module() }

        val userA = client.postJson(
            "/api/v1/auth/register",
            """{"email":"addrowner@example.com","password":"S3cret!pass","fullName":"Addr Owner","phone":"+79130000810"}""",
        )
        val tokenA = userA.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(tokenA)

        val userB = client.postJson(
            "/api/v1/auth/register",
            """{"email":"addrforeign@example.com","password":"S3cret!pass","fullName":"Addr Foreign","phone":"+79130000811"}""",
        )
        val tokenB = userB.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(tokenB)

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"1"}""", tokenA)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        val putForeign = client.put("/api/v1/addresses/$addressId") {
            contentType(ContentType.Application.Json)
            bearerAuth(tokenB)
            setBody("""{"city":"SPB","street":"Nevsky","house":"2","apartment":"3"}""")
        }
        assertEquals(HttpStatusCode.NotFound, putForeign.status)
        assertEquals("ADDRESS_NOT_FOUND", putForeign.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)

        val deleteForeign = client.delete("/api/v1/addresses/$addressId") { bearerAuth(tokenB) }
        assertEquals(HttpStatusCode.NotFound, deleteForeign.status)
        assertEquals("ADDRESS_NOT_FOUND", deleteForeign.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что отмена заказа возвращает товар на склад (stock до и после совпадает). */
    @Test
    fun cancelOrderReturnsStock() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"cancelstock@example.com","password":"S3cret!pass","fullName":"CancelStock","phone":"+79130000805"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
        val before = client.get("/api/v1/products/$productId") { bearerAuth(accessToken) }
        val stockBefore = before.bodyJson().jsonObject["stock"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Lenina","house":"1","apartment":"1"}""", accessToken)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", accessToken)
        val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)
        val orderId = order.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(orderId)

        client.post("/api/v1/orders/$orderId/cancel") { bearerAuth(accessToken) }
        val after = client.get("/api/v1/products/$productId") { bearerAuth(accessToken) }
        val stockAfter = after.bodyJson().jsonObject["stock"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        assertEquals(stockBefore, stockAfter)
    }

    /** Проверяет валидацию переходов статусов заказа: не-админ → 403, пропуск статуса → 409 INVALID_STATUS_TRANSITION. */
    @Test
    fun orderStatusTransitionsRejectInvalidMoves() = testApplication {
        System.setProperty("shopkmp.admin.emails", "admin@shopkmp.local")
        application { module() }

        val adminToken = client.postJson(
            "/api/v1/auth/register",
            """{"email":"admin@shopkmp.local","password":"AdminPass!1","fullName":"Admin","phone":"+79130000999"}""",
        ).bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(adminToken)

        val userToken = client.postJson(
            "/api/v1/auth/register",
            """{"email":"noadmin@example.com","password":"S3cret!pass","fullName":"NoAdmin","phone":"+79130000806"}""",
        ).bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(userToken)

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Test","house":"1","apartment":"1"}""", userToken)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        // Создаём заказ с ON_DELIVERY, confirm → PAID
        client.postJson("/api/v1/cart/items", """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""", userToken)
        val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"ON_DELIVERY"}""", userToken)
        val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        val orderId = order.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(paymentId)
        assertNotNull(orderId)

        client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(userToken) }

        // Не-админ → 403
        val nonAdminAttempt = client.post("/api/v1/orders/$orderId/status") {
            contentType(ContentType.Application.Json)
            bearerAuth(userToken)
            setBody("""{"status":"ASSEMBLING"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, nonAdminAttempt.status)

        // Админ: корректный переход PAID → ASSEMBLING
        val validTransition = client.post("/api/v1/orders/$orderId/status") {
            contentType(ContentType.Application.Json)
            bearerAuth(adminToken)
            setBody("""{"status":"ASSEMBLING"}""")
        }
        assertEquals(HttpStatusCode.OK, validTransition.status)
        assertEquals("ASSEMBLING", validTransition.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        // Пропуск статуса ASSEMBLING → COMPLETED (минуя DELIVERING) запрещён
        val skipTransition = client.post("/api/v1/orders/$orderId/status") {
            contentType(ContentType.Application.Json)
            bearerAuth(adminToken)
            setBody("""{"status":"COMPLETED"}""")
        }
        assertEquals(HttpStatusCode.Conflict, skipTransition.status)
        assertEquals("INVALID_STATUS_TRANSITION", skipTransition.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)

        System.clearProperty("shopkmp.admin.emails")
    }

    /** Проверяет, что отмена заказа с AUTHORIZED карточной оплатой делает refund и возвращает stock. */
    @Test
    fun cancelOrderOnAuthorizedCardPaymentRefundsAndReturnsStock() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"cardcancel@example.com","password":"S3cret!pass","fullName":"CardCancel","phone":"+79130000807"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
        val before = client.get("/api/v1/products/$productId") { bearerAuth(accessToken) }
        val stockBefore = before.bodyJson().jsonObject["stock"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Gorky","house":"3","apartment":"7"}""", accessToken)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", accessToken)
        val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)
        val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        val orderId = order.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(paymentId)
        assertNotNull(orderId)

        client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(accessToken) }

        val getPayment = client.get("/api/v1/payments/$paymentId") { bearerAuth(accessToken) }
        assertEquals("AUTHORIZED", getPayment.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val cancel = client.post("/api/v1/orders/$orderId/cancel") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.OK, cancel.status)
        assertEquals("CANCELLED", cancel.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val paymentAfter = client.get("/api/v1/payments/$paymentId") { bearerAuth(accessToken) }
        assertEquals("REFUNDED", paymentAfter.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val after = client.get("/api/v1/products/$productId") { bearerAuth(accessToken) }
        val stockAfter = after.bodyJson().jsonObject["stock"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        assertEquals(stockBefore, stockAfter)
    }

    /** Проверяет, что userId при регистрации совпадает с id из /users/me после логина. */
    @Test
    fun registerLoginReturnsConsistentUserId() = testApplication {
        application { module() }
        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"h3test@example.com","password":"S3cret!pass","fullName":"H3 Test","phone":"+79130000901"}""",
        )
        assertEquals(HttpStatusCode.Created, register.status)
        val registerUserId = register.bodyJson().jsonObject["userId"]?.jsonPrimitive?.content
        assertNotNull(registerUserId)

        val login = client.postJson(
            "/api/v1/auth/login",
            """{"email":"h3test@example.com","password":"S3cret!pass"}""",
        )
        assertEquals(HttpStatusCode.OK, login.status)
        val loginAccessToken = login.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(loginAccessToken)

        val me = client.get("/api/v1/users/me") { bearerAuth(loginAccessToken) }
        assertEquals(HttpStatusCode.OK, me.status)
        val meId = me.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(meId)
        assertEquals("H3 Test", me.bodyJson().jsonObject["fullName"]?.jsonPrimitive?.content)
        assertEquals("+79130000901", me.bodyJson().jsonObject["phone"]?.jsonPrimitive?.content)
        assertEquals(registerUserId, meId)
    }

    /** Проверяет, что доступ к файлу аватара ограничен: владелец → 200, без токена → 401, чужой → 403. */
    @Test
    fun avatarFetchEnforcesOwnership() = testApplication {
        application { module() }
        val userA = client.postJson(
            "/api/v1/auth/register",
            """{"email":"avatar-a@example.com","password":"S3cret!pass","fullName":"Avatar A","phone":"+79130000902"}""",
        )
        val tokenA = userA.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(tokenA)

        val userB = client.postJson(
            "/api/v1/auth/register",
            """{"email":"avatar-b@example.com","password":"S3cret!pass","fullName":"Avatar B","phone":"+79130000903"}""",
        )
        val tokenB = userB.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(tokenB)

        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53,
            0xDE.toByte(), 0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41,
            0x54, 0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(),
            0xC0.toByte(), 0x00, 0x00, 0x00, 0x03, 0x00, 0x01, 0x6F,
            0x9D.toByte(), 0x4A, 0x57, 0x00, 0x00, 0x00, 0x00, 0x49,
            0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        val boundary = "testBound"
        val body = buildMultipartBody(boundary, "file", "avatar.png", "image/png", pngBytes)
        val uploadResp = client.put("/api/v1/users/me/avatar") {
            bearerAuth(tokenA)
            contentType(ContentType.parse("multipart/form-data; boundary=$boundary"))
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, uploadResp.status)
        val avatarUrl = uploadResp.bodyJson().jsonObject["avatarUrl"]?.jsonPrimitive?.content
        assertNotNull(avatarUrl)

        client.get(avatarUrl) { bearerAuth(tokenA) }.apply { assertEquals(HttpStatusCode.OK, status) }
        client.get(avatarUrl) { }.apply { assertEquals(HttpStatusCode.Unauthorized, status) }
        client.get(avatarUrl) { bearerAuth(tokenB) }.apply { assertEquals(HttpStatusCode.Forbidden, status) }
    }

    /** Проверяет, что поисковый запрос с SQL-инъекцией (`' OR 1=1--`) обрабатывается как литерал и не ломает систему. */
    @Test
    fun searchSQLInjectionIsTreatedAsLiteral() = testApplication {
        application { module() }
        val search = client.get("/api/v1/products/search?q=%27%20OR%201%3D1--") { }
        assertEquals(HttpStatusCode.OK, search.status)
        val items = search.bodyJson().jsonObject["items"]?.jsonArray
        assertNotNull(items)
    }

    /** Проверяет автоотмену просроченных заказов с AUTHORIZED оплатой: возврат на склад и рефанд. */
    @Test
    fun cancelExpiredOrdersRefundsAuthorizedPayment() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"expireauth@example.com","password":"S3cret!pass","fullName":"Expire Auth","phone":"+79130000610"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
        val before = client.get("/api/v1/products/$productId") { bearerAuth(accessToken) }
        val stockBefore = before.bodyJson().jsonObject["stock"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0

        val address = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tverskaya","house":"2","apartment":"3"}""", accessToken)
        val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(addressId)

        client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", accessToken)
        val order = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""", accessToken)
        assertEquals(HttpStatusCode.Created, order.status)
        val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        val orderId = order.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertNotNull(paymentId)
        assertNotNull(orderId)

        client.post("/api/v1/payments/$paymentId/confirm") { bearerAuth(accessToken) }

        val paymentBefore = client.get("/api/v1/payments/$paymentId") { bearerAuth(accessToken) }
        assertEquals("AUTHORIZED", paymentBefore.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        // Искусственно старим заказ на 3 часа через прямое обновление в БД
        runBlocking {
            withContext(Dispatchers.IO) {
                transaction {
                    OrdersTable.update({ OrdersTable.id eq uuidFrom(orderId) }) {
                        it[OrdersTable.createdAt] = Instant.now().minusSeconds(10800)
                    }
                }
            }
        }

        // Запускаем обработчик просроченных заказов
        runBlocking {
            OrderService(MockPaymentGatewayClient()).cancelExpiredOrders(60, 60)
        }

        val orderAfter = client.get("/api/v1/orders/$orderId") { bearerAuth(accessToken) }
        assertEquals("CANCELLED", orderAfter.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val paymentAfter = client.get("/api/v1/payments/$paymentId") { bearerAuth(accessToken) }
        assertEquals("REFUNDED", paymentAfter.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

        val after = client.get("/api/v1/products/$productId") { bearerAuth(accessToken) }
        val stockAfter = after.bodyJson().jsonObject["stock"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        assertEquals(stockBefore, stockAfter)
    }

    /** Вычисляет HMAC-SHA256 подпись для валидации вебхуков платёжного шлюза. */
    private fun hmacHex(secret: String, body: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
