package com.example.kursovikkmp.backend

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Тесты PIN-блокировок: 5 неверных попыток → блокировка,
 * 3 блокировки → удаление устройства, проверка эндпоинта сессии,
 * конфликты при создании PIN на занятом устройстве.
 */
class PinLockoutTest {
    private val json = Json { ignoreUnknownKeys = true }

    /** Устанавливает тестовый режим и локальный auth-бэкенд. */
    @BeforeTest
    fun setup() {
        System.setProperty("shopkmp.auth.backend", "local")
        System.setProperty("shopkmp.test", "true")
    }

    /** Очищает системные свойства после теста. */
    @AfterTest
    fun cleanup() {
        System.clearProperty("shopkmp.auth.backend")
        System.clearProperty("shopkmp.test")
    }

    /** Проверяет, что при неверном PIN возвращается 401 с количеством оставшихся попыток в details. */
    @Test
    fun invalidPinReturnsAttemptsLeft() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"pinuser@example.com","password":"S3cret!pass","fullName":"Pin User","phone":"+79130000010"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        client.postJson(
            "/api/v1/auth/pin",
            """{"deviceId":"11111111-1111-1111-1111-111111111120","deviceName":"Pixel 8","pin":"4821"}""",
            accessToken,
        )

        // Неверный PIN — должна быть 401 с attemptsLeft в details
        val wrongPin = client.postJson(
            "/api/v1/auth/pin/login",
            """{"deviceId":"11111111-1111-1111-1111-111111111120","pin":"0000"}""",
        )
        assertEquals(HttpStatusCode.Unauthorized, wrongPin.status)
        val body = wrongPin.bodyJson().jsonObject
        assertEquals("INVALID_PIN", body["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
        // attemptsLeft должен присутствовать в details
        val details = body["error"]?.jsonObject?.get("details")?.jsonObject
        assertNotNull(details)
        assertNotNull(details["attemptsLeft"])
    }

    /** Проверяет, что после 5 неверных попыток PIN блокируется (423 PIN_LOCKED). */
    @Test
    fun fiveFailedAttemptsLockPin() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"lockpin@example.com","password":"S3cret!pass","fullName":"Lock User","phone":"+79130000011"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        client.postJson(
            "/api/v1/auth/pin",
            """{"deviceId":"22222222-2222-2222-2222-222222222221","deviceName":"Pixel 8","pin":"4821"}""",
            accessToken,
        )

        // 5 неверных попыток
        repeat(5) {
            client.postJson(
                "/api/v1/auth/pin/login",
                """{"deviceId":"22222222-2222-2222-2222-222222222221","pin":"0000"}""",
            )
        }

        // 6-я попытка — должен быть 423 PIN_LOCKED
        val lockedResponse = client.postJson(
            "/api/v1/auth/pin/login",
            """{"deviceId":"22222222-2222-2222-2222-222222222221","pin":"0000"}""",
        )
        assertEquals(HttpStatusCode(423, "Locked"), lockedResponse.status)
        val body = lockedResponse.bodyJson().jsonObject
        assertEquals("PIN_LOCKED", body["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
        val details = body["error"]?.jsonObject?.get("details")?.jsonObject
        assertNotNull(details)
        assertNotNull(details["lockedUntil"])
    }

    /** Проверяет, что GET /auth/session возвращает профиль пользователя, device и cartItemsCount. */
    @Test
    fun sessionEndpointReturnsUserProfile() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"sessionuser@example.com","password":"S3cret!pass","fullName":"Session User","phone":"+79130000012"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        // M1: GET /auth/session возвращает профиль пользователя в SessionResponse
        val session = client.get("/api/v1/auth/session") { bearerAuth(accessToken) }
        assertEquals(HttpStatusCode.OK, session.status)
        val sessionBody = session.bodyJson().jsonObject
        val userObj = sessionBody["user"]?.jsonObject
        assertNotNull(userObj)
        assertEquals("sessionuser@example.com", userObj["email"]?.jsonPrimitive?.content)
        assertNotNull(sessionBody["device"])
        assertNotNull(sessionBody["cartItemsCount"])
    }

    /** Проверяет, что создание PIN с deviceId другого пользователя возвращает 409 PIN_ALREADY_SET. */
    @Test
    fun createPinSharedDeviceIdReturns409() = testApplication {
        application { module() }

        val userA = client.postJson(
            "/api/v1/auth/register",
            """{"email":"sharedpin-a@example.com","password":"S3cret!pass","fullName":"User A","phone":"+79130000101"}""",
        )
        val tokenA = userA.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(tokenA)

        client.postJson(
            "/api/v1/auth/pin",
            """{"deviceId":"33333333-3333-3333-3333-333333333333","deviceName":"Shared Device","pin":"4821"}""",
            tokenA,
        )

        val userB = client.postJson(
            "/api/v1/auth/register",
            """{"email":"sharedpin-b@example.com","password":"S3cret!pass","fullName":"User B","phone":"+79130000102"}""",
        )
        val tokenB = userB.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(tokenB)

        val conflict = client.postJson(
            "/api/v1/auth/pin",
            """{"deviceId":"33333333-3333-3333-3333-333333333333","deviceName":"Shared Device","pin":"5139"}""",
            tokenB,
        )
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        val body = conflict.bodyJson().jsonObject
        assertEquals("PIN_ALREADY_SET", body["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что повторное создание PIN тем же пользователем на том же устройстве возвращает 409. */
    @Test
    fun createPinSameUserSameDeviceReturns409() = testApplication {
        application { module() }

        val register = client.postJson(
            "/api/v1/auth/register",
            """{"email":"duplicatepin@example.com","password":"S3cret!pass","fullName":"Dup Pin User","phone":"+79130000103"}""",
        )
        val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
        assertNotNull(accessToken)

        client.postJson(
            "/api/v1/auth/pin",
            """{"deviceId":"44444444-4444-4444-4444-444444444444","deviceName":"Pixel 8","pin":"4821"}""",
            accessToken,
        )

        val duplicate = client.postJson(
            "/api/v1/auth/pin",
            """{"deviceId":"44444444-4444-4444-4444-444444444444","deviceName":"Pixel 8","pin":"5139"}""",
            accessToken,
        )
        assertEquals(HttpStatusCode.Conflict, duplicate.status)
        val body = duplicate.bodyJson().jsonObject
        assertEquals("PIN_ALREADY_SET", body["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
    }

    /** Проверяет, что запрос сессии без токена возвращает 401. */
    @Test
    fun sessionEndpointReturns401WithoutToken() = testApplication {
        application { module() }

        val session = client.get("/api/v1/auth/session")
        assertEquals(HttpStatusCode.Unauthorized, session.status)
    }

    /** Отправляет JSON POST-запрос с опциональным Bearer-токеном. */
    private suspend fun io.ktor.client.HttpClient.postJson(
        path: String,
        body: String,
        bearerToken: String? = null,
    ) = post(path) {
        contentType(ContentType.Application.Json)
        bearerToken?.let { bearerAuth(it) }
        setBody(body)
    }

    /** Парсит тело HTTP-ответа в JsonElement. */
    private suspend fun io.ktor.client.statement.HttpResponse.bodyJson() =
        json.parseToJsonElement(bodyAsText())
}
