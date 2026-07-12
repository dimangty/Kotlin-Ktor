package com.example.kursovikkmp.backend

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertEquals

// M2: при сбое Redis rate limiter должен fallback'нуть на in-memory, а не fail-open.
class AuthRateLimiterTest {

    @BeforeTest
    fun setup() {
        System.setProperty("REDIS_URL", "redis://localhost:1")
        System.setProperty("shopkmp.auth.backend", "local")
        System.setProperty("shopkmp.test", "true")
        System.setProperty("shopkmp.rateLimit.enabled", "true")
    }

    @AfterTest
    fun cleanup() {
        System.clearProperty("REDIS_URL")
        System.clearProperty("TRUSTED_PROXIES")
        System.clearProperty("shopkmp.auth.backend")
        System.clearProperty("shopkmp.test")
        System.clearProperty("shopkmp.rateLimit.enabled")
    }

    @Test
    fun xffWithIpv6ReturnsIpv6() = testApplication {
        System.setProperty("TRUSTED_PROXIES", "127.0.0.1,0:0:0:0:0:0:0:1,::1,localhost")
        application { module() }
        val limit = AppConstants.LOGIN_LIMIT
        val responses = mutableListOf<HttpStatusCode>()
        repeat(limit + 2) {
            val response = client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"unknown@example.com","password":"wrong"}""")
                header("X-Forwarded-For", "2001:db8::1")
            }
            responses.add(response.status)
        }
        repeat(limit) {
            assertEquals(HttpStatusCode.Unauthorized, responses[it], "IPv6 request $it should be allowed")
        }
        assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit], "IPv6 request over limit should be rate limited")
        assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit + 1], "IPv6 request over limit should be rate limited")
        val other = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"unknown@example.com","password":"wrong"}""")
            header("X-Forwarded-For", "2001:db8::2")
        }
        assertEquals(HttpStatusCode.Unauthorized, other.status, "Different IPv6 should not be limited")
    }

    @Test
    fun xffChainReturnsRightmostNonProxy() = testApplication {
        System.setProperty("TRUSTED_PROXIES", "10.0.0.1,10.0.0.2,127.0.0.1,0:0:0:0:0:0:0:1,::1,localhost")
        application { module() }
        val limit = AppConstants.LOGIN_LIMIT
        val responses = mutableListOf<HttpStatusCode>()
        repeat(limit + 2) {
            val response = client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"unknown@example.com","password":"wrong"}""")
                header("X-Forwarded-For", "192.168.1.100, 10.0.0.1, 10.0.0.2")
            }
            responses.add(response.status)
        }
        repeat(limit) {
            assertEquals(HttpStatusCode.Unauthorized, responses[it])
        }
        assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit], "Rightmost non-proxy client should be rate limited")
        assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit + 1])
        val other = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"unknown@example.com","password":"wrong"}""")
            header("X-Forwarded-For", "192.168.1.200, 10.0.0.1, 10.0.0.2")
        }
        assertEquals(HttpStatusCode.Unauthorized, other.status, "Different client IP should not be limited by previous chain")
    }

    @Test
    fun xffOnlyTrustedProxiesFallsBackToRemote() = testApplication {
        System.setProperty("TRUSTED_PROXIES", "10.0.0.1,10.0.0.2,127.0.0.1,0:0:0:0:0:0:0:1,::1,localhost")
        application { module() }
        val limit = AppConstants.LOGIN_LIMIT
        val responses = mutableListOf<HttpStatusCode>()
        repeat(limit + 2) {
            val response = client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"unknown@example.com","password":"wrong"}""")
                header("X-Forwarded-For", "10.0.0.1, 10.0.0.2")
            }
            responses.add(response.status)
        }
        repeat(limit) {
            assertEquals(HttpStatusCode.Unauthorized, responses[it])
        }
        assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit], "All-trusted XFF should fall back to remote")
        assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit + 1])
        val noXff = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"unknown@example.com","password":"wrong"}""")
        }
        assertEquals(HttpStatusCode(429, "Too Many Requests"), noXff.status, "Request without XFF from same remote should also be limited (fallback to remote)")
    }

    @Test
    fun redisFailureFallsBackToInMemoryLimit() = testApplication {
        application { module() }
        val limit = AppConstants.LOGIN_LIMIT
        val responses = mutableListOf<HttpStatusCode>()
        repeat(limit + 2) {
            val response = client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"unknown@example.com","password":"wrong"}""")
            }
            responses.add(response.status)
        }
        // Первые limit запросов должны быть allowed (получаем 401 Unauthorized, а не 429)
        repeat(limit) {
            assertEquals(HttpStatusCode.Unauthorized, responses[it], "Request $it should be allowed")
        }
        // Запросы за лимитом должны получить 429
        assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit], "Request over limit should be rate limited")
        assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit + 1], "Request over limit should be rate limited")
    }

    @Test
    fun redisDenyBranchRejectsOverLimit() {
        val dockerAvailable = runCatching {
            DockerClientFactory.instance().client()
            true
        }.getOrDefault(false)
        if (!dockerAvailable) {
            println("redisDenyBranchRejectsOverLimit skipped: Docker not available")
            return
        }
        val redis = GenericContainer("redis:7-alpine")
            .withExposedPorts(6379)
        redis.start()
        try {
            val redisUrl = "redis://${redis.host}:${redis.getMappedPort(6379)}"
            System.setProperty("REDIS_URL", redisUrl)
            testApplication {
                application { module() }
                val limit = AppConstants.LOGIN_LIMIT
                val responses = mutableListOf<HttpStatusCode>()
                repeat(limit + 2) {
                    val response = client.post("/api/v1/auth/login") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"email":"unknown@example.com","password":"wrong"}""")
                    }
                    responses.add(response.status)
                }
                repeat(limit) {
                    assertEquals(HttpStatusCode.Unauthorized, responses[it], "Request $it should be allowed")
                }
                assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit], "Request $limit should be rate limited (Redis deny branch)")
                assertEquals(HttpStatusCode(429, "Too Many Requests"), responses[limit + 1], "Request ${limit + 1} should be rate limited (Redis deny branch)")
            }
        } finally {
            redis.stop()
        }
    }

    @Test
    fun pinDevicesNotRateLimitedWhenPinEndpointExhausted() = testApplication {
        application { module() }
        val limit = AppConstants.PIN_LIMIT
        val pinBody = """{"deviceId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa","deviceName":"test","pin":"1234"}"""
        repeat(limit + 2) {
            client.post("/api/v1/auth/pin") {
                contentType(ContentType.Application.Json)
                setBody(pinBody)
            }
        }
        val pinDevices = client.get("/api/v1/auth/pin/devices")
        assertNotEquals(HttpStatusCode(429, "Too Many Requests"), pinDevices.status, "GET /auth/pin/devices must not be rate-limited")
    }
}
