package com.example.kursovikkmp.backend

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class PostgresIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private val dockerAvailable: Boolean = runCatching {
            DockerClientFactory.instance().client()
            true
        }.getOrDefault(false)

        private val postgres: PostgreSQLContainer<*>? = if (dockerAvailable) {
            PostgreSQLContainer("postgres:16-alpine")
                .withDatabaseName("shopkmp_test")
                .withUsername("test")
                .withPassword("test")
                .also { it.start() }
        } else null
    }

    @BeforeTest
    fun setUp() {
        if (!dockerAvailable) return
        val pg = postgres ?: return
        System.setProperty("DATABASE_URL", pg.jdbcUrl)
        System.setProperty("POSTGRES_USER", pg.username)
        System.setProperty("POSTGRES_PASSWORD", pg.password)
        System.setProperty("shopkmp.auth.backend", "local")
        System.clearProperty("shopkmp.test")
    }

    @AfterTest
    fun tearDown() {
        System.clearProperty("DATABASE_URL")
        System.clearProperty("POSTGRES_USER")
        System.clearProperty("POSTGRES_PASSWORD")
        System.clearProperty("shopkmp.auth.backend")
    }

    @Test
    fun smokeCheckoutOnPostgres() {
        if (!dockerAvailable) {
            println("PostgresIntegrationTest skipped: Docker not available")
            return
        }
        testApplication {
            application { module() }

            val register = client.postJson(
                "/api/v1/auth/register",
                """{"email":"pgbuyer@example.com","password":"S3cret!pass","fullName":"PG Buyer","phone":"+79130000100"}""",
            )
            assertEquals(HttpStatusCode.Created, register.status)
            val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
            assertNotNull(accessToken)

            val address = client.postJson(
                "/api/v1/addresses",
                """{"city":"Novosibirsk","street":"Krasny","house":"1","apartment":"1"}""",
                accessToken,
            )
            assertEquals(HttpStatusCode.Created, address.status)
            val addressId = address.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            assertNotNull(addressId)

            val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
            val cart = client.postJson(
                "/api/v1/cart/items",
                """{"productId":"$productId","quantity":2}""",
                accessToken,
            )
            assertEquals(HttpStatusCode.OK, cart.status)

            val order = client.postJson(
                "/api/v1/orders",
                """{"deliveryAddressId":"$addressId","paymentMethod":"CARD","comment":"Test order"}""",
                accessToken,
            )
            assertEquals(HttpStatusCode.Created, order.status)
            val orderBody = order.bodyJson()
            val paymentId = orderBody.jsonObject["paymentId"]?.jsonPrimitive?.content
            assertNotNull(paymentId)
            assertEquals("CREATED", orderBody.jsonObject["status"]?.jsonPrimitive?.content)

            val payment = client.post("/api/v1/payments/$paymentId/confirm") {
                bearerAuth(accessToken)
            }
            assertEquals(HttpStatusCode.OK, payment.status)
            assertEquals("AUTHORIZED", payment.bodyJson().jsonObject["status"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun searchUsesTsvectorOnPostgres() {
        if (!dockerAvailable) {
            println("PostgresIntegrationTest skipped: Docker not available")
            return
        }
        testApplication {
            application { module() }
            val search = client.postJson(
                "/api/v1/products/search?q=%D0%BD%D0%B0%D1%83%D1%88%D0%BD%D0%B8%D0%BA%D0%B8",
                "{}",
            )
            assertEquals(HttpStatusCode.OK, search.status)
            val body = search.bodyJson()
            val items = body.jsonObject["items"]?.jsonArray
            assertNotNull(items)
        }
    }

    @Test
    fun orderIdempotencyReplaysSameOrderOnPostgres() {
        if (!dockerAvailable) {
            println("PostgresIntegrationTest skipped: Docker not available")
            return
        }
        testApplication {
            application { module() }
            val register = client.postJson(
                "/api/v1/auth/register",
                """{"email":"pgidemp@example.com","password":"S3cret!pass","fullName":"PG Idem","phone":"+79130000200"}""",
            )
            assertEquals(HttpStatusCode.Created, register.status)
            val accessToken = register.bodyJson().jsonObject["accessToken"]?.jsonPrimitive?.content
            assertNotNull(accessToken)

            val addressResp = client.postJson(
                "/api/v1/addresses",
                """{"city":"Moscow","street":"Tverskaya","house":"1","apartment":"2"}""",
                accessToken,
            )
            assertEquals(HttpStatusCode.Created, addressResp.status)
            val addressId = addressResp.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            assertNotNull(addressId)

            val productId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"
            client.postJson(
                "/api/v1/cart/items",
                """{"productId":"$productId","quantity":1}""",
                accessToken,
            )
            val order1 = client.post("/api/v1/orders") {
                bearerAuth(accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"deliveryAddressId":"$addressId","paymentMethod":"CARD","comment":"Test"}""")
                header("Idempotency-Key", "pg-test-key-1")
            }
            assertEquals(HttpStatusCode.Created, order1.status)
            val orderId1 = order1.bodyJson().jsonObject["id"]?.jsonPrimitive?.content

            val order2 = client.post("/api/v1/orders") {
                bearerAuth(accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"deliveryAddressId":"$addressId","paymentMethod":"CARD","comment":"Test"}""")
                header("Idempotency-Key", "pg-test-key-1")
            }
            assertEquals(HttpStatusCode.Created, order2.status)
            val orderId2 = order2.bodyJson().jsonObject["id"]?.jsonPrimitive?.content
            assertEquals(orderId1, orderId2)
        }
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

    private suspend fun io.ktor.client.statement.HttpResponse.bodyJson() =
        json.parseToJsonElement(bodyAsText())
}
