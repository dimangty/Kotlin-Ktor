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

/**
 * Тесты идемпотентности заказов: ключ Idempotency-Key скоупирован
 * по (key, user_id, endpoint). Один и тот же ключ от разных
 * пользователей не вызывает коллизию — оба запроса успешны (201).
 */
class OrderServiceTest {
    private val json = Json { ignoreUnknownKeys = true }

    /** Устанавливает тестовый режим и локальный auth-бэкенд. */
    @BeforeTest
    fun setUp() {
        System.setProperty("shopkmp.auth.backend", "local")
        System.setProperty("shopkmp.test", "true")
    }

    /** Очищает системные свойства после теста. */
    @AfterTest
    fun tearDown() {
        System.clearProperty("shopkmp.auth.backend")
        System.clearProperty("shopkmp.test")
    }

    /** Проверяет, что один и тот же Idempotency-Key от разных пользователей создаёт оба заказа (без коллизии). */
    @Test
    fun orderIdempotencyKeyConflictWithOtherUserReturns201() = testApplication {
        application { module() }
        val idempotencyKey = "M4-conflict-key"
        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"

        // User A: успешный заказ, который записывает idempotency-ключ в БД
        val tokenA = registerUserAndGetToken(client, "order-m4-a@example.com")
        val addressA = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"1"}""", tokenA)
        val addressIdA = addressA.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertEquals(HttpStatusCode.Created, addressA.status)
        require(addressIdA != null)
        client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", tokenA)
        val orderA = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressIdA","paymentMethod":"ON_DELIVERY"}""", tokenA, idempotencyKey)
        assertEquals(HttpStatusCode.Created, orderA.status)

        // User B: тот же idempotency-ключ, но другой пользователь.
        // Idempotency-Key скоупирован по (key, user_id, endpoint), поэтому
        // коллизия между пользователями не вызывает 500 — заказ создаётся успешно.
        val tokenB = registerUserAndGetToken(client, "order-m4-b@example.com")
        val addressB = client.postJson("/api/v1/addresses", """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"2"}""", tokenB)
        val addressIdB = addressB.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
        assertEquals(HttpStatusCode.Created, addressB.status)
        require(addressIdB != null)
        client.postJson("/api/v1/cart/items", """{"productId":"$productId","quantity":1}""", tokenB)
        val orderB = client.postJson("/api/v1/orders", """{"deliveryAddressId":"$addressIdB","paymentMethod":"ON_DELIVERY"}""", tokenB, idempotencyKey)
        assertEquals(HttpStatusCode.Created, orderB.status)
    }

    /** Регистрирует пользователя и возвращает access-токен. */
    private suspend fun registerUserAndGetToken(client: HttpClient, email: String): String {
        val response = client.postJson("/api/v1/auth/register", """{"email":"$email","password":"S3cret!pass","fullName":"M1 Test","phone":"+79130000700"}""")
        assertEquals(HttpStatusCode.Created, response.status)
        val token = response.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        require(token != null)
        return token
    }

    /** Отправляет JSON POST-запрос с опциональным Bearer-токеном и Idempotency-Key. */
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

    /** Парсит тело HTTP-ответа в JsonElement. */
    private suspend fun HttpResponse.bodyJson() =
        json.parseToJsonElement(bodyAsText())
}
