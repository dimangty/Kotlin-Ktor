package com.example.kursovikkmp.backend

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Тесты обработки платёжных вебхуков: валидация HMAC-подписи,
 * защита от повторной обработки, смена статусов платежа.
 */
class PaymentServiceTest {
    private val json = Json { ignoreUnknownKeys = true }

    /** Устанавливает тестовый режим и секрет вебхука. */
    @BeforeTest
    fun setUp() {
        System.setProperty("shopkmp.auth.backend", "local")
        System.setProperty("shopkmp.test", "true")
        System.setProperty("PAYMENT_WEBHOOK_SECRET", "test_webhook_secret")
    }

    /** Очищает системные свойства после теста. */
    @AfterTest
    fun tearDown() {
        System.clearProperty("shopkmp.auth.backend")
        System.clearProperty("shopkmp.test")
        System.clearProperty("PAYMENT_WEBHOOK_SECRET")
    }

    /** Проверяет успешный захват платежа через вебхук с валидной HMAC-подписью. */
    @Test
    fun webhookValidSignatureCapturesPayment() = testApplication {
        application { module() }

        val accessToken = client.registerAndGetToken("wh-capture@example.com")
        val paymentId = client.createAuthorizedPayment(accessToken)

        val body = """{"paymentId":"$paymentId","status":"CAPTURED","transactionId":"tx-capture-1"}"""
        val timestamp = Instant.now().epochSecond
        val webhookId = "wh-capture-test-1"
        val signature = hmacHex("test_webhook_secret", "$timestamp:$webhookId:$body")

        val response = client.post("/api/v1/payments/webhook") {
            contentType(ContentType.Application.Json)
            header("X-Webhook-Timestamp", timestamp.toString())
            header("X-Webhook-Id", webhookId)
            header("X-Webhook-Signature", signature)
            setBody(body)
        }
        assertEquals(HttpStatusCode.NoContent, response.status)

        val payment = client.get("/api/v1/payments/$paymentId") { bearerAuth(accessToken) }
        assertEquals("CAPTURED", payment.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
    }

    /** Проверяет, что вебхук с невалидной подписью отклоняется с 401 INVALID_SIGNATURE. */
    @Test
    fun webhookInvalidSignatureReturns401() = testApplication {
        application { module() }

        val accessToken = client.registerAndGetToken("wh-bad-sig@example.com")
        val paymentId = client.createAuthorizedPayment(accessToken)

        val body = """{"paymentId":"$paymentId","status":"CAPTURED"}"""
        val timestamp = Instant.now().epochSecond

        val response = client.post("/api/v1/payments/webhook") {
            contentType(ContentType.Application.Json)
            header("X-Webhook-Timestamp", timestamp.toString())
            header("X-Webhook-Id", "wh-bad-sig-test")
            header("X-Webhook-Signature", "bad_signature_value")
            setBody(body)
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(
            "INVALID_SIGNATURE",
            response.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content,
        )
    }

    /** Проверяет, что повторный вебхук с тем же webhookId возвращает 409 ALREADY_PROCESSED. */
    @Test
    fun webhookReplayReturns409Conflict() = testApplication {
        application { module() }

        val accessToken = client.registerAndGetToken("wh-replay@example.com")
        val paymentId = client.createAuthorizedPayment(accessToken)

        val body = """{"paymentId":"$paymentId","status":"CAPTURED","transactionId":"tx-replay"}"""
        val timestamp = Instant.now().epochSecond
        val webhookId = "wh-replay-test-1"
        val signature = hmacHex("test_webhook_secret", "$timestamp:$webhookId:$body")

        val first = client.post("/api/v1/payments/webhook") {
            contentType(ContentType.Application.Json)
            header("X-Webhook-Timestamp", timestamp.toString())
            header("X-Webhook-Id", webhookId)
            header("X-Webhook-Signature", signature)
            setBody(body)
        }
        assertEquals(HttpStatusCode.NoContent, first.status)

        val second = client.post("/api/v1/payments/webhook") {
            contentType(ContentType.Application.Json)
            header("X-Webhook-Timestamp", timestamp.toString())
            header("X-Webhook-Id", webhookId)
            header("X-Webhook-Signature", signature)
            setBody(body)
        }
        assertEquals(HttpStatusCode.Conflict, second.status)
        assertEquals(
            "ALREADY_PROCESSED",
            second.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content,
        )
    }

    /** Проверяет, что вебхук для несуществующего платежа возвращает 404 PAYMENT_NOT_FOUND. */
    @Test
    fun webhookNonExistentPaymentReturns404() = testApplication {
        application { module() }

        val nonExistentId = "22222222-2222-2222-2222-222222222222"
        val body = """{"paymentId":"$nonExistentId","status":"CAPTURED"}"""
        val timestamp = Instant.now().epochSecond
        val webhookId = "wh-nonexistent-test"
        val signature = hmacHex("test_webhook_secret", "$timestamp:$webhookId:$body")

        val response = client.post("/api/v1/payments/webhook") {
            contentType(ContentType.Application.Json)
            header("X-Webhook-Timestamp", timestamp.toString())
            header("X-Webhook-Id", webhookId)
            header("X-Webhook-Signature", signature)
            setBody(body)
        }
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals(
            "PAYMENT_NOT_FOUND",
            response.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content,
        )
    }

    /** Проверяет, что вебхук на платёж в статусе PENDING возвращает 409 INVALID_PAYMENT_STATUS. */
    @Test
    fun webhookOnPendingPaymentReturns409() = testApplication {
        application { module() }

        val secondUserToken = client.registerAndGetToken("wh-pending@example.com")
        val addressId = client.createAddress(secondUserToken)
        client.addToCart(secondUserToken)
        val order = client.postJson(
            "/api/v1/orders",
            """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""",
            secondUserToken,
        )
        val pendingPaymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        assertNotNull(pendingPaymentId)

        val body = """{"paymentId":"$pendingPaymentId","status":"CAPTURED","transactionId":"tx-pending"}"""
        val timestamp = Instant.now().epochSecond
        val webhookId = "wh-pending-test"
        val signature = hmacHex("test_webhook_secret", "$timestamp:$webhookId:$body")

        val response = client.post("/api/v1/payments/webhook") {
            contentType(ContentType.Application.Json)
            header("X-Webhook-Timestamp", timestamp.toString())
            header("X-Webhook-Id", webhookId)
            header("X-Webhook-Signature", signature)
            setBody(body)
        }
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals(
            "INVALID_PAYMENT_STATUS",
            response.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content,
        )
    }

    /** Проверяет, что вебхук со статусом FAILED переводит платёж в FAILED. */
    @Test
    fun webhookFailedStatusTransitionsToFailed() = testApplication {
        application { module() }

        val accessToken = client.registerAndGetToken("wh-failed@example.com")
        val paymentId = client.createAuthorizedPayment(accessToken)

        val body = """{"paymentId":"$paymentId","status":"FAILED","transactionId":"tx-failed-1"}"""
        val timestamp = Instant.now().epochSecond
        val webhookId = "wh-failed-test"
        val signature = hmacHex("test_webhook_secret", "$timestamp:$webhookId:$body")

        val response = client.post("/api/v1/payments/webhook") {
            contentType(ContentType.Application.Json)
            header("X-Webhook-Timestamp", timestamp.toString())
            header("X-Webhook-Id", webhookId)
            header("X-Webhook-Signature", signature)
            setBody(body)
        }
        assertEquals(HttpStatusCode.NoContent, response.status)

        val payment = client.get("/api/v1/payments/$paymentId") { bearerAuth(accessToken) }
        assertEquals("FAILED", payment.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
    }

    /** Регистрирует пользователя и возвращает access-токен. */
    private suspend fun HttpClient.registerAndGetToken(email: String): String {
        val response = postJson(
            "/api/v1/auth/register",
            """{"email":"$email","password":"S3cret!pass","fullName":"Test User","phone":"+79130000800"}""",
        )
        assertEquals(HttpStatusCode.Created, response.status)
        val token = response.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        require(token != null)
        return token
    }

    /** Создаёт адрес доставки и возвращает его id. */
    private suspend fun HttpClient.createAddress(token: String): String {
        val response = postJson(
            "/api/v1/addresses",
            """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"1"}""",
            token,
        )
        assertEquals(HttpStatusCode.Created, response.status)
        val id = response.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        require(id != null)
        return id
    }

    /** Добавляет тестовый товар в корзину. */
    private suspend fun HttpClient.addToCart(token: String) {
        postJson(
            "/api/v1/cart/items",
            """{"productId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1","quantity":1}""",
            token,
        )
    }

    /** Создаёт заказ, подтверждает платёж до AUTHORIZED и возвращает paymentId. */
    private suspend fun HttpClient.createAuthorizedPayment(token: String): String {
        val addressId = createAddress(token)
        addToCart(token)
        val order = postJson(
            "/api/v1/orders",
            """{"deliveryAddressId":"$addressId","paymentMethod":"CARD"}""",
            token,
        )
        assertEquals(HttpStatusCode.Created, order.status)
        val paymentId = order.bodyJson().jsonObject["paymentId"]?.jsonPrimitive?.content
        require(paymentId != null)

        val confirm = post("/api/v1/payments/$paymentId/confirm") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, confirm.status)
        assertEquals("AUTHORIZED", confirm.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
        return paymentId
    }

    /** Отправляет JSON POST-запрос с опциональным Bearer-токеном. */
    private suspend fun HttpClient.postJson(
        path: String,
        body: String,
        bearerToken: String? = null,
    ) = post(path) {
        contentType(ContentType.Application.Json)
        bearerToken?.let { bearerAuth(it) }
        setBody(body)
    }

    /** Парсит тело HTTP-ответа в JsonElement. */
    private suspend fun HttpResponse.bodyJson() =
        json.parseToJsonElement(bodyAsText())

    /** Вычисляет HMAC-SHA256 подпись в hex-формате. */
    private fun hmacHex(secret: String, body: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
