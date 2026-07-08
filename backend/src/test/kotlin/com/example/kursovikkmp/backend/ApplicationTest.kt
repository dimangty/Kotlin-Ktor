package com.example.kursovikkmp.backend

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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

    @Test
    fun publicCatalogEndpointsReturnSeededData() = testApplication {
        application { module() }

        val health = client.get("/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertEquals("UP", health.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)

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

    @Test
    fun webhookSignatureValidation() = testApplication {
        System.setProperty("shopkmp.admin.emails", "admin@example.com")
        System.setProperty("PAYMENT_WEBHOOK_SECRET", "test_webhook_secret")
        try {
            application { module() }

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

            val body = """{"paymentId":"$paymentId","status":"CAPTURED","transactionId":"tx-1"}"""
            val timestamp = Instant.now().epochSecond
            val webhookId = "wh-id-1"
            val signedPayload = "$timestamp:$webhookId:$body"
            val signature = hmacHex("test_webhook_secret", signedPayload)

            val valid = client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", webhookId)
                header("X-Webhook-Signature", signature)
                setBody(body)
            }
            assertEquals(HttpStatusCode.NoContent, valid.status)

            val replay = client.post("/api/v1/payments/webhook") {
                contentType(ContentType.Application.Json)
                header("X-Webhook-Timestamp", timestamp.toString())
                header("X-Webhook-Id", webhookId)
                header("X-Webhook-Signature", signature)
                setBody(body)
            }
            assertEquals(HttpStatusCode.Conflict, replay.status)
            assertEquals("ALREADY_PROCESSED", replay.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)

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

    private suspend fun io.ktor.client.HttpClient.postJson(
        path: String,
        body: String,
        bearerToken: String? = null,
    ) = post(path) {
        contentType(ContentType.Application.Json)
        bearerToken?.let { bearerAuth(it) }
        setBody(body)
    }

    private suspend fun io.ktor.client.HttpClient.patchJson(
        path: String,
        body: String,
        bearerToken: String,
    ) = patch(path) {
        contentType(ContentType.Application.Json)
        bearerAuth(bearerToken)
        setBody(body)
    }

    private suspend fun io.ktor.client.statement.HttpResponse.bodyJson() =
        json.parseToJsonElement(bodyAsText())

    private fun hmacHex(secret: String, body: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
