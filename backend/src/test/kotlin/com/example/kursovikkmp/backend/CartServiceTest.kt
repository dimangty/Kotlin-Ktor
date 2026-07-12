package com.example.kursovikkmp.backend

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Тесты сервиса корзины: добавление товаров, обработка неактивных товаров,
 * конкурентное объединение количества одного товара.
 */
class CartServiceTest {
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
        System.clearProperty("shopkmp.admin.emails")
    }

    /** Проверяет базовое добавление товара в корзину и корректность ответа. */
    @Test
    fun addCartItemBasic() = testApplication {
        application { module() }
        val token = client.registerAndGetToken("cart-basic@example.com")
        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"

        val response = client.postJson(
            "/api/v1/cart/items",
            """{"productId":"$productId","quantity":3}""",
            token,
        )
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyJson()
        val items = body.jsonObject["items"]?.jsonArray
        assertNotNull(items)
        assertEquals(1, items.size)
        assertEquals(3, items[0].jsonObject["quantity"]?.jsonPrimitive?.content?.toInt())
        assertEquals(productId, items[0].jsonObject["productId"]?.jsonPrimitive?.content)
    }

    /** Проверяет, что добавление неактивного товара возвращает PRODUCT_INACTIVE. */
    @Test
    fun addCartItemInactiveProductReturnsError() {
        System.setProperty("shopkmp.admin.emails", "cart-admin@example.com")
        testApplication {
            application { module() }

            val adminToken = client.registerAndGetToken("cart-admin@example.com")
            val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"

            client.putJson(
                "/api/v1/admin/products/$productId",
                """{"isActive":false}""",
                adminToken,
            )

            val regularToken = client.registerAndGetToken("cart-inactive-user@example.com")
            val response = client.postJson(
                "/api/v1/cart/items",
                """{"productId":"$productId","quantity":1}""",
                regularToken,
            )
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(
                "PRODUCT_INACTIVE",
                response.bodyJson().jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content,
            )
        }
    }

    /** Проверяет, что конкурентное добавление одного товара суммирует количество, а не дублирует позиции. */
    @Test
    fun addCartItemConcurrentSameProductMergesQuantity() = testApplication {
        application { module() }
        val token = client.registerAndGetToken("cart-concurrent@example.com")
        val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
        val N = 8

        coroutineScope {
            (1..N).map {
                async {
                    client.postJson(
                        "/api/v1/cart/items",
                        """{"productId":"$productId","quantity":1}""",
                        token,
                    )
                }
            }.awaitAll()
        }

        val cart = client.get("/api/v1/cart") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, cart.status)
        val cartBody = cart.bodyJson()
        val items = cartBody.jsonObject["items"]?.jsonArray
        assertNotNull(items)
        assertEquals(1, items.size, "Expected exactly one cart item after concurrent adds")
        assertEquals(N, items[0].jsonObject["quantity"]?.jsonPrimitive?.content?.toInt(),
            "Expected total quantity $N after $N concurrent additions")
    }

    /** Регистрирует пользователя с указанным email и возвращает access-токен. */
    private suspend fun HttpClient.registerAndGetToken(email: String): String {
        val response = postJson(
            "/api/v1/auth/register",
            """{"email":"$email","password":"S3cret!pass","fullName":"Test User","phone":"+79130000801"}""",
        )
        assertEquals(HttpStatusCode.Created, response.status)
        val token = response.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        require(token != null)
        return token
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

    /** Отправляет JSON PUT-запрос с опциональным Bearer-токеном. */
    private suspend fun HttpClient.putJson(
        path: String,
        body: String,
        bearerToken: String? = null,
    ) = put(path) {
        contentType(ContentType.Application.Json)
        bearerToken?.let { bearerAuth(it) }
        setBody(body)
    }

    /** Парсит тело HTTP-ответа в JsonElement. */
    private suspend fun HttpResponse.bodyJson() =
        json.parseToJsonElement(bodyAsText())
}
