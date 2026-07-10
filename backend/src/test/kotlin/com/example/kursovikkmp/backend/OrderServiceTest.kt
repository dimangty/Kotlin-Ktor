package com.example.kursovikkmp.backend

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

// M1: если внутри createOrder вылетает 23505 по другому constraint (а не
// idempotency-key), fallback на cached ответ должен быть недоступен, и сервер
// должен вернуть 500, а не молчаливый старый заказ.
class OrderServiceTest {
    private val json = Json { ignoreUnknownKeys = true }

    @BeforeTest
    fun setUp() {
        System.setProperty("shopkmp.auth.backend", "local")
        System.setProperty("shopkmp.test", "true")
    }

    @AfterTest
    fun tearDown() {
        System.clearProperty("shopkmp.auth.backend")
        System.clearProperty("shopkmp.test")
    }

    @Test
    fun orderIdempotencyKeyConflictWithOtherUserReturns500() = testApplication {
        application { module() }
        val idempotencyKey = "M1-conflict-key"
        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"

        // User A: успешный заказ, который записывает idempotency-ключ в БД
        val tokenA = registerUserAndGetToken(client, "order-m1-a@example.com")
        val addressA = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"1"}""", tokenA)
        val addressIdA = addressA.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertEquals(HttpStatusCode.Created, addressA.status)
        require(addressIdA != null)
        client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", tokenA)
        val orderA = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressIdA","paymentMethod":"ON_DELIVERY"}""", tokenA, idempotencyKey)
        assertEquals(HttpStatusCode.Created, orderA.status)

        // User B: тот же idempotency-ключ, но другой пользователь.
        // Первый cache-miss по userId пропускает, создание заказа проходит,
        // но insert в idempotency_keys ломается на 23505 (уникальный ключ).
        // Cache-miss повторно, поэтому не должен вернуться чужой заказ —
        // должен вернуться 500.
        val tokenB = registerUserAndGetToken(client, "order-m1-b@example.com")
        val addressB = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"2"}""", tokenB)
        val addressIdB = addressB.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertEquals(HttpStatusCode.Created, addressB.status)
        require(addressIdB != null)
        client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", tokenB)
        val orderB = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressIdB","paymentMethod":"ON_DELIVERY"}""", tokenB, idempotencyKey)
        assertEquals(HttpStatusCode.InternalServerError, orderB.status)
    }

    private suspend fun registerUserAndGetToken(client: HttpClient, email: String): String {
        val response = client.postJson("/api/v1/auth/register", """{"email":"$email","password":"S3cret!pass","fullName":"M1 Test","phone":"+79130000700"}""")
        assertEquals(HttpStatusCode.Created, response.status)
        val token = response.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        require(token != null)
        return token
    }

    private suspend fun HttpClient.postJson(
        path: String,
        body: String,
        bearerToken: String? = null,
        idempotencyKey: String? = null,
    ) = post(path) {
        contentType(ContentType.Application.Json)
        bearerToken?.let { bearerAuth(it) }
        idempotencyKey?.let { header("Idempotency-Key", it) }
        setBody(body)
    }

    private suspend fun HttpResponse.bodyJson() =
        json.parseToJsonElement(bodyAsText())
}
