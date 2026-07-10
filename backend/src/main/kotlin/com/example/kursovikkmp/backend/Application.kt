package com.example.kursovikkmp.backend

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.principal
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.auth0.jwk.JwkProviderBuilder
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import javax.imageio.ImageIO
import redis.clients.jedis.JedisPool
import redis.clients.jedis.JedisPoolConfig
import redis.clients.jedis.Protocol

fun main() {
    System.setProperty("java.awt.headless", "true")
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        module()
    }.start(wait = true)
}

internal val TraceIdKey = AttributeKey<String>("TraceId")

fun Application.module() {
    val appJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    val appConfig = AppConfig.fromEnvironment()
    DatabaseFactory.init(appConfig)
    val keycloak = KeycloakAuthBackend.fromEnvironment()
    val store = ShopStore(keycloak, appConfig)
    val accessLog = AccessLog(System.getenv("ACCESS_LOG_PATH"))
    val adminAuditLog = AdminAuditLog(System.getenv("ADMIN_AUDIT_LOG_PATH"))

    environment.monitor.subscribe(ApplicationStopping) {
        accessLog.close()
        adminAuditLog.close()
    }

    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val orderExpiryMinutes = System.getenv("ORDER_EXPIRY_MINUTES")?.toIntOrNull() ?: 15
    val orderAuthorizedExpiryMinutes = System.getenv("ORDER_AUTHORIZED_EXPIRY_MINUTES")?.toIntOrNull() ?: 120
    backgroundScope.launch {
        while (isActive) {
            runCatching { store.cancelExpiredOrders(orderExpiryMinutes, orderAuthorizedExpiryMinutes) }
                .onFailure { System.err.println("Expired order cleanup failed: ${it.message}") }
            delay(AppConstants.ORDER_EXPIRY_INTERVAL_MS)
        }
    }

    backgroundScope.launch {
        while (isActive) {
            runCatching { store.cleanupExpiredWebhooks(AppConstants.WEBHOOK_TTL_SECONDS) }
                .onFailure { System.err.println("Webhook cleanup failed: ${it.message}") }
            delay(AppConstants.WEBHOOK_CLEANUP_INTERVAL_MS)
        }
    }

    backgroundScope.launch {
        while (isActive) {
            runCatching { store.cleanupExpiredIdempotencyKeys(AppConstants.IDEMPOTENCY_TTL_SECONDS) }
                .onFailure { System.err.println("Idempotency key cleanup failed: ${it.message}") }
            delay(AppConstants.IDEMPOTENCY_CLEANUP_INTERVAL_MS)
        }
    }

    install(CallLogging)
    install(ContentNegotiation) {
        json(appJson)
    }
    // CORS configuration: CORS_ALLOW_ALL=true + Authorization header is opt-in.
    // Must never be enabled in production — any origin with credentials is insecure.
    // Refused unless APP_ENV is local or test.
    install(CORS) {
        val appEnv = (System.getenv("APP_ENV") ?: System.getProperty("app.env") ?: "").trim().lowercase()
        val corsAllowAll = System.getenv("CORS_ALLOW_ALL")?.equals("true", ignoreCase = true) == true
            || System.getProperty("cors.allow.all") == "true"
        val allowedOrigins = System.getenv("ALLOWED_ORIGINS")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("allowed.origins")?.takeIf { it.isNotBlank() }
        if (corsAllowAll) {
            if (appEnv != "local" && appEnv != "test") {
                System.err.println("ERROR: CORS_ALLOW_ALL=true is only permitted when APP_ENV=local|test (current: '$appEnv'). Refusing to enable anyHost().")
            } else {
                System.err.println("WARNING: CORS anyHost() enabled (APP_ENV=$appEnv). Not for production use.")
                anyHost()
            }
        }
        if (allowedOrigins != null && !corsAllowAll) {
            allowedOrigins.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { allowHost(it) }
        }
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Put)
    }
    if (keycloak != null) {
        val jwkProvider = JwkProviderBuilder(java.net.URI.create("${keycloak.issuer}/protocol/openid-connect/certs").toURL())
            .cached(10, 24, java.util.concurrent.TimeUnit.HOURS)
            .rateLimited(10, 1, java.util.concurrent.TimeUnit.MINUTES)
            .build()
        install(Authentication) {
            jwt("keycloak-jwt") {
                realm = keycloak.issuer
                verifier(jwkProvider, keycloak.issuer)
                validate { credential ->
                    val audValues = credential.payload.audience
                    val azp = credential.payload.getClaim("azp").asString()
                    if (keycloak.clientId in audValues || keycloak.clientId == azp) {
                        JWTPrincipal(credential.payload)
                    } else null
                }
            }
        }
    }
    val authRateLimiter = AuthRateLimiter()
    if (!appConfig.isTest) {
        intercept(ApplicationCallPipeline.Call) {
            val path = call.request.uri.removePrefix("/api/v1")
            if (path.startsWith("/auth/register") || path.startsWith("/auth/login") ||
                path.startsWith("/auth/refresh") || path.startsWith("/auth/pin") ||
                path.startsWith("/users/me/change-password")) {
                if (!authRateLimiter.allow(call)) {
                    throw ApiException(HttpStatusCode(429, "Too Many Requests"), "RATE_LIMIT_EXCEEDED", "Too many requests, please try later")
                }
            }
        }
    }
    install(StatusPages) {
        exception<ApiException> { call, cause ->
            call.respondError(cause.status, cause.code, cause.message, cause.details)
        }
        exception<BadRequestException> { call, _ ->
            call.respondError(HttpStatusCode.BadRequest, "BAD_REQUEST", "Malformed or invalid request")
        }
        exception<Throwable> { call, cause ->
            val traceId = call.attributes.getOrNull(TraceIdKey) ?: uuid()
            call.application.environment.log.error("Unhandled error while processing ${call.request.uri} traceId=$traceId", cause)
            call.respondError(HttpStatusCode.InternalServerError, "INTERNAL_ERROR", "Internal error")
        }
    }
    intercept(ApplicationCallPipeline.Monitoring) {
        val startedAt = System.currentTimeMillis()
        val traceId = uuid()
        call.attributes.put(TraceIdKey, traceId)
        try {
            proceed()
        } finally {
            accessLog.write(
                method = call.request.httpMethod.value,
                uri = call.request.uri,
                status = call.response.status()?.value ?: HttpStatusCode.OK.value,
                durationMs = System.currentTimeMillis() - startedAt,
                userAgent = call.request.headers[HttpHeaders.UserAgent],
                traceId = traceId,
            )
        }
    }

    routing {
        get("/health") {
            call.respond(mapOf("status" to "UP", "service" to "ShopKMP backend", "time" to now()))
        }
        get("/health/ready") {
            val dbUp = runCatching {
                transaction { exec("SELECT 1") { } }
                true
            }.getOrDefault(false)
            if (dbUp) {
                call.respondText(
                    """{"status":"UP","checks":{"db":"UP"}}""",
                    io.ktor.http.ContentType.Application.Json,
                )
            } else {
                call.respondText(
                    """{"status":"DOWN","checks":{"db":"DOWN"}}""",
                    io.ktor.http.ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
            }
        }
        get("/images/products/{name}") {
            val name = call.parameters["name"] ?: ""
            if (name.contains("..") || name.contains("/") || name.contains("\\")) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            val exists = transaction { ProductImagesTable.selectAll().where { ProductImagesTable.url eq name }.any() }
            if (!exists) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            call.respondBytes(MockImages.productPng(name), ContentType.Image.PNG)
        }
        get("/uploads/{path...}") {
            val requestPath = call.parameters.getAll("path")?.joinToString("/") ?: ""
            if (requestPath.startsWith("users/")) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            val uploadsRoot = Path.of(System.getenv("UPLOADS_DIR") ?: "uploads").toAbsolutePath().normalize()
            val file = uploadsRoot.resolve(requestPath).toAbsolutePath().normalize()
            if (!file.startsWith(uploadsRoot) || !Files.exists(file) || !Files.isRegularFile(file)) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            call.respondFile(file.toFile())
        }
        if (keycloak != null) {
            authenticate("keycloak-jwt") {
                get("/uploads/users/{path...}") {
                    val principal = call.principal<JWTPrincipal>()
                        ?: run {
                            call.respond(HttpStatusCode.Unauthorized)
                            return@get
                        }
                    val userId = principal.payload.subject
                        ?: run {
                            call.respond(HttpStatusCode.Unauthorized)
                            return@get
                        }
                    val requestPath = call.parameters.getAll("path")?.joinToString("/") ?: ""
                    val pathUserId = requestPath.substringBefore('/')
                    val isAdmin = "admin" in extractRolesFromJWTPrincipal(principal)
                    if (pathUserId != userId && !isAdmin) {
                        call.respond(HttpStatusCode.Forbidden)
                        return@get
                    }
                    val uploadsRoot = Path.of(System.getenv("UPLOADS_DIR") ?: "uploads").toAbsolutePath().normalize()
                    val file = uploadsRoot.resolve("users/$requestPath").toAbsolutePath().normalize()
                    if (!file.startsWith(uploadsRoot) || !Files.exists(file) || !Files.isRegularFile(file)) {
                        call.respond(HttpStatusCode.NotFound)
                        return@get
                    }
                    call.respondFile(file.toFile())
                }
            }
        } else {
            get("/uploads/users/{path...}") {
                val token = call.request.headers[HttpHeaders.Authorization]
                    ?.removePrefix("Bearer")?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: run {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@get
                    }
                val user = runCatching { store.userByAccessToken(token) }.getOrNull()
                    ?: run {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@get
                    }
                val requestPath = call.parameters.getAll("path")?.joinToString("/") ?: ""
                val pathUserId = requestPath.substringBefore('/')
                if (pathUserId != user.id && !user.isAdmin) {
                    call.respond(HttpStatusCode.Forbidden)
                    return@get
                }
                val uploadsRoot = Path.of(System.getenv("UPLOADS_DIR") ?: "uploads").toAbsolutePath().normalize()
                val file = uploadsRoot.resolve("users/$requestPath").toAbsolutePath().normalize()
                if (!file.startsWith(uploadsRoot) || !Files.exists(file) || !Files.isRegularFile(file)) {
                    call.respond(HttpStatusCode.NotFound)
                    return@get
                }
                call.respondFile(file.toFile())
            }
        }
        get("/swagger") {
            call.respondText(swaggerUiHtml, io.ktor.http.ContentType.Text.Html)
        }
        get("/openapi.json") {
            call.respondText(openApiSpecJson, io.ktor.http.ContentType.Application.Json)
        }
        get("/swagger-ui/swagger-ui.css") {
            val css = javaClass.classLoader.getResourceAsStream("swagger-ui/swagger-ui.css")?.readAllBytes()
                ?: byteArrayOf()
            call.respondBytes(css, ContentType("text", "css"))
        }
        get("/swagger-ui/swagger-ui-bundle.js") {
            val js = javaClass.classLoader.getResourceAsStream("swagger-ui/swagger-ui-bundle.js")?.readAllBytes()
                ?: byteArrayOf()
            call.respondBytes(js, ContentType("application", "javascript"))
        }

        route("/api/v1") {
            authPublicRoutes(store)
            if (keycloak != null) {
                authenticate("keycloak-jwt") {
                    authProtectedRoutes(store)
                    userRoutes(store)
                    productProtectedRoutes(store, adminAuditLog)
                    cartRoutes(store)
                    orderRoutes(store, adminAuditLog)
                    addressRoutes(store)
                    paymentProtectedRoutes(store, adminAuditLog)
                    reviewRoutes(store)
                }
            } else {
                authProtectedRoutes(store)
                userRoutes(store)
                productProtectedRoutes(store, adminAuditLog)
                cartRoutes(store)
                orderRoutes(store, adminAuditLog)
                addressRoutes(store)
                paymentProtectedRoutes(store, adminAuditLog)
                reviewRoutes(store)
            }
            categoryRoutes(store)
            productPublicRoutes(store)
            paymentPublicRoutes(store, appConfig)
        }
    }
}

private class AuthRateLimiter {
    private data class Window(val hits: Int, val resetAt: Long)

    private val buckets = ConcurrentHashMap<String, Window>()
    private val loginLimit = AppConstants.LOGIN_LIMIT
    private val registerLimit = AppConstants.REGISTER_LIMIT
    private val refreshLimit = AppConstants.REFRESH_LIMIT
    private val pinLoginLimit = AppConstants.PIN_LOGIN_LIMIT
    private val pinLimit = AppConstants.PIN_LIMIT
    private val changePasswordLimit = AppConstants.CHANGE_PASSWORD_LIMIT
    private val windowSeconds = AppConstants.RATE_WINDOW_SECONDS
    private val maxBuckets = AppConstants.RATE_LIMIT_MAX_BUCKETS

    private val trustedProxies: Set<String> = System.getenv("TRUSTED_PROXIES")
        ?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }?.toSet() ?: emptySet()

    private val redisPool: JedisPool? = runCatching {
        val url = System.getenv("REDIS_URL")?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val uri = java.net.URI.create(url)
        val cfg = JedisPoolConfig().apply { maxTotal = 16; maxIdle = 8; minIdle = 2 }
        if (uri.host != null) {
            JedisPool(cfg, uri.host, uri.port.coerceAtLeast(1), Protocol.DEFAULT_TIMEOUT, uri.userInfo?.takeIf { it.contains(":") }?.substringAfter(":"))
        } else null
    }.getOrNull()

    init {
        if (redisPool == null) {
            System.err.println("WARNING: REDIS_URL is not set; AuthRateLimiter falls back to in-memory per-instance buckets. Rate limits are NOT enforced across replicas. Set REDIS_URL for distributed rate limiting.")
        }
        Thread({
            while (true) {
                try {
                    Thread.sleep(60_000)
                    sweepExpired()
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) { }
            }
        }, "AuthRateLimiter-sweeper").apply { isDaemon = true; start() }
    }

    private fun sweepExpired() {
        val now = System.currentTimeMillis()
        val iterator = buckets.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.resetAt <= now) {
                iterator.remove()
            }
        }
        if (buckets.size > maxBuckets) {
            val entries = buckets.entries.toList().sortedBy { it.value.resetAt }
            val toRemove = entries.take((buckets.size - maxBuckets).coerceAtLeast(1))
            toRemove.forEach { buckets.remove(it.key) }
        }
    }

    private fun clientIp(call: ApplicationCall): String {
        val remote = call.request.local.remoteAddress
        if (trustedProxies.isNotEmpty() && remote in trustedProxies) {
            val forwarded = call.request.headers["X-Forwarded-For"]
                ?.split(",")?.map { it.trim() }?.firstOrNull { it.isNotBlank() }
            if (forwarded != null && forwarded.matches(Regex("""^\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}$"""))) {
                return forwarded
            }
        }
        return remote
    }

    fun allow(call: ApplicationCall): Boolean {
        val ip = clientIp(call)
        val path = call.request.uri.removePrefix("/api/v1")
        val key = when {
            path.startsWith("/auth/register") -> "reg:$ip"
            path.startsWith("/auth/login") -> "login:$ip"
            path.startsWith("/auth/refresh") -> "refresh:$ip"
            path.startsWith("/auth/pin/login") -> "pinlogin:$ip"
            path.startsWith("/auth/pin") -> "pin:$ip"
            path.startsWith("/users/me/change-password") -> "changepw:$ip"
            else -> return true
        }
        val limit = when {
            path.startsWith("/auth/register") -> registerLimit
            path.startsWith("/auth/login") -> loginLimit
            path.startsWith("/auth/refresh") -> refreshLimit
            path.startsWith("/auth/pin/login") -> pinLoginLimit
            path.startsWith("/auth/pin") -> pinLimit
            path.startsWith("/users/me/change-password") -> changePasswordLimit
            else -> return true
        }
        val redis = redisPool
        if (redis != null) {
            return redisAllow(redis, key, limit)
        }
        val now = System.currentTimeMillis()
        val window = buckets.compute(key) { _, existing ->
            if (existing == null || now > existing.resetAt) {
                Window(1, now + windowSeconds * 1000)
            } else {
                Window(existing.hits + 1, existing.resetAt)
            }
        }
        return window!!.hits <= limit
    }

    private fun redisAllow(pool: JedisPool, key: String, limit: Int): Boolean {
        return runCatching {
            pool.resource.use { jedis ->
                val script = """
                    local count = redis.call('INCR', KEYS[1])
                    if count == 1 then
                        redis.call('EXPIRE', KEYS[1], ARGV[1])
                    end
                    return count <= tonumber(ARGV[2])
                """.trimIndent()
                (jedis.eval(script, 1, "rl:$key", windowSeconds.toString(), limit.toString()) as Long) == 1L
            }
        }.getOrElse { true }
    }
}

internal class AdminAuditLog(path: String?) {
    private val path: Path? = path?.let(Path::of)
    private val logQueue = java.util.concurrent.LinkedBlockingQueue<String>(10_000)
    private val writerThread: Thread?
    @Volatile private var running = true

    init {
        writerThread = if (path != null) {
            Thread({
                while (running) {
                    val entries = mutableListOf<String>()
                    val head = logQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (head != null) entries.add(head) else continue
                    logQueue.drainTo(entries, 99)
                    flushEntries(entries)
                }
                val remaining = mutableListOf<String>()
                logQueue.drainTo(remaining)
                if (remaining.isNotEmpty()) flushEntries(remaining)
            }, "AdminAuditLog-writer").apply { isDaemon = true; start() }
        } else {
            null
        }
    }

    fun close() {
        running = false
        try { writerThread?.join(5000) } catch (_: InterruptedException) { }
    }

    fun write(action: String, userId: String, resourceType: String, resourceId: String, details: String? = null, traceId: String) {
        if (path == null || writerThread == null) return
        val timestamp = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString()
        val entry = buildJsonObject {
            put("time", timestamp)
            put("action", action)
            put("userId", userId)
            put("resourceType", resourceType)
            put("resourceId", resourceId)
            if (details != null) put("details", details)
            put("traceId", traceId)
        }.toString() + "\n"
        if (!logQueue.offer(entry)) {
            System.err.println("AdminAuditLog queue full, dropping entry")
        }
    }

    private fun flushEntries(entries: List<String>) {
        val target = path ?: return
        runCatching {
            target.parent?.let { parent ->
                if (!Files.exists(parent)) {
                    Files.createDirectories(parent)
                }
            }
            Files.writeString(
                target,
                entries.joinToString(""),
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        }.onFailure { error ->
            System.err.println("Failed to write admin audit log to $target: ${error.message}")
        }
    }
}

private class AccessLog(path: String?) {
    private val path: Path? = path?.let(Path::of)
    private val logQueue = java.util.concurrent.LinkedBlockingQueue<String>(10_000)
    private val writerThread: Thread?
    @Volatile private var running = true

    init {
        writerThread = if (path != null) {
            Thread({
                while (running) {
                    val entries = mutableListOf<String>()
                    val head = logQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (head != null) entries.add(head) else continue
                    logQueue.drainTo(entries, 99)
                    flushEntries(entries)
                }
                val remaining = mutableListOf<String>()
                logQueue.drainTo(remaining)
                if (remaining.isNotEmpty()) flushEntries(remaining)
            }, "AccessLog-writer").apply { isDaemon = true; start() }
        } else {
            null
        }
    }

    fun close() {
        running = false
        try { writerThread?.join(5000) } catch (_: InterruptedException) { }
    }

    fun write(method: String, uri: String, status: Int, durationMs: Long, userAgent: String?, traceId: String? = null) {
        if (path == null || writerThread == null) return
        val timestamp = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString()
        val entry = buildJsonObject {
            put("time", timestamp)
            put("method", method)
            put("uri", uri)
            put("status", status)
            put("durationMs", durationMs)
            put("userAgent", userAgent.orEmpty())
            if (traceId != null) put("traceId", traceId)
        }.toString() + "\n"
        if (!logQueue.offer(entry)) {
            System.err.println("AccessLog queue full, dropping entry")
        }
    }

    private fun flushEntries(entries: List<String>) {
        val target = path ?: return
        runCatching {
            target.parent?.let { parent ->
                if (!Files.exists(parent)) {
                    Files.createDirectories(parent)
                }
            }
            Files.writeString(
                target,
                entries.joinToString(""),
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        }.onFailure { error ->
            System.err.println("Failed to write access log to $target: ${error.message}")
        }
    }
}

private suspend fun ApplicationCall.respondError(
    status: HttpStatusCode,
    code: String,
    message: String,
    details: Map<String, String>? = null,
) {
    val traceId = attributes.getOrNull(TraceIdKey) ?: uuid()
    respond(status, ApiErrorResponse(ApiError(code, message, traceId, details)))
}

internal suspend fun ApplicationCall.respondWithStatus(status: HttpStatusCode) {
    respond(status)
}

internal suspend fun ApplicationCall.respondWithStatus(status: HttpStatusCode, message: Any) {
    respond(status, message)
}

internal fun uuid(): String = UUID.randomUUID().toString()

internal fun now(): String = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString()

internal fun nowInstant(): Instant = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)

private object MockImages {
    private val fallbackPng = byteArrayOf(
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

    private val cache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    fun productPng(name: String): ByteArray =
        cache.computeIfAbsent(name) {
            runCatching { generateProductPng(it) }.getOrElse { e ->
                System.err.println("java.awt image generation failed, using fallback PNG: ${e.message}")
                fallbackPng
            }
        }

    private fun generateProductPng(name: String): ByteArray {
        val hue = (name.hashCode().and(0x7FFFFFFF).toFloat() / Int.MAX_VALUE.toFloat() * 0.66f) % 1f
        val color1 = Color.getHSBColor(hue, 0.12f, 0.95f)
        val color2 = Color.getHSBColor(hue, 0.20f, 0.82f)
        val accent = Color.getHSBColor(hue, 0.55f, 0.35f)
        val image = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.paint = GradientPaint(0f, 0f, color1, 640f, 480f, color2)
            graphics.fillRect(0, 0, 640, 480)
            graphics.color = accent
            graphics.fillRoundRect(96, 84, 448, 312, 36, 36)
            val textColor = if (hue < 0.5f) color2.darker() else color1.darker()
            graphics.color = textColor
            graphics.font = Font(Font.SANS_SERIF, Font.BOLD, 42)
            val displayName = name.substringBeforeLast('.').take(20)
            graphics.drawString(displayName, 180, 356)
            graphics.font = Font(Font.SANS_SERIF, Font.PLAIN, 24)
            graphics.drawString("ShopKMP", 260, 390)
        } finally {
            graphics.dispose()
        }
        ByteArrayOutputStream().use { output ->
            ImageIO.write(image, "png", output)
            return output.toByteArray()
        }
    }
}

private val swaggerUiHtml = """
<!DOCTYPE html>
<html>
<head>
    <title>ShopKMP API</title>
    <!-- swagger-ui v5.32.8 — update via npm: npm install swagger-ui-dist@latest -->
    <link rel="stylesheet" href="/swagger-ui/swagger-ui.css">
</head>
<body>
    <div id="swagger-ui"></div>
    <script src="/swagger-ui/swagger-ui-bundle.js"></script>
    <script>
        SwaggerUIBundle({
            url: '/openapi.json',
            dom_id: '#swagger-ui',
        });
    </script>
</body>
</html>
""".trimIndent()

private val openApiSpecJson = """
{
  "openapi": "3.0.3",
  "info": { "title": "ShopKMP API", "version": "1.0.0" },
  "servers": [{ "url": "/api/v1" }],
  "security": [{ "bearerAuth": [] }],
  "components": {
    "securitySchemes": {
      "bearerAuth": { "type": "http", "scheme": "bearer", "bearerFormat": "JWT" }
    },
    "schemas": {
      "ApiError": {
        "type": "object",
        "properties": {
          "code": { "type": "string" },
          "message": { "type": "string" },
          "traceId": { "type": "string" },
          "details": { "type": "object", "additionalProperties": { "type": "string" } }
        }
      },
      "ApiErrorResponse": {
        "type": "object",
        "properties": { "error": { "${'\$'}ref": "#/components/schemas/ApiError" } }
      },
      "RegisterRequest": {
        "type": "object",
        "required": ["email", "password", "fullName", "phone"],
        "properties": {
          "email": { "type": "string", "format": "email" },
          "password": { "type": "string", "minLength": 8 },
          "fullName": { "type": "string", "minLength": 1, "maxLength": 255 },
          "phone": { "type": "string", "example": "+79130000000" }
        }
      },
      "LoginRequest": {
        "type": "object",
        "required": ["email", "password"],
        "properties": {
          "email": { "type": "string" },
          "password": { "type": "string" }
        }
      },
      "TokenResponse": {
        "type": "object",
        "properties": {
          "userId": { "type": "string" },
          "accessToken": { "type": "string" },
          "refreshToken": { "type": "string" },
          "expiresIn": { "type": "integer" }
        }
      },
      "UserDto": {
        "type": "object",
        "properties": {
          "id": { "type": "string" },
          "email": { "type": "string" },
          "fullName": { "type": "string" },
          "phone": { "type": "string" },
          "avatarUrl": { "type": "string", "nullable": true },
          "defaultAddressId": { "type": "string", "nullable": true },
          "createdAt": { "type": "string" }
        }
      },
      "ProductSummaryDto": {
        "type": "object",
        "properties": {
          "id": { "type": "string" },
          "categoryId": { "type": "string" },
          "name": { "type": "string" },
          "description": { "type": "string" },
          "price": { "type": "string" },
          "discountPrice": { "type": "string", "nullable": true },
          "stock": { "type": "integer" },
          "rating": { "type": "number", "nullable": true },
          "imageUrls": { "type": "array", "items": { "type": "string" } },
          "reviewsCount": { "type": "integer" }
        }
      },
      "ProductDto": {
        "allOf": [
          { "${'\$'}ref": "#/components/schemas/ProductSummaryDto" },
          { "type": "object", "properties": { "isActive": { "type": "boolean" } } }
        ]
      },
      "OrderDto": {
        "type": "object",
        "properties": {
          "id": { "type": "string" },
          "number": { "type": "integer" },
          "userId": { "type": "string" },
          "status": { "type": "string", "enum": ["CREATED", "PAID", "ASSEMBLING", "DELIVERING", "COMPLETED", "CANCELLED"] },
          "items": { "type": "array", "items": { "${'\$'}ref": "#/components/schemas/OrderItemDto" } },
          "totalAmount": { "type": "string" },
          "deliveryAddressId": { "type": "string" },
          "paymentId": { "type": "string", "nullable": true },
          "createdAt": { "type": "string" },
          "comment": { "type": "string", "nullable": true }
        }
      },
      "OrderItemDto": {
        "type": "object",
        "properties": {
          "productId": { "type": "string" },
          "productName": { "type": "string" },
          "quantity": { "type": "integer" },
          "priceSnapshot": { "type": "string" }
        }
      },
      "CartDto": {
        "type": "object",
        "properties": {
          "id": { "type": "string" },
          "userId": { "type": "string" },
          "items": { "type": "array", "items": { "${'\$'}ref": "#/components/schemas/CartItemDto" } },
          "totalAmount": { "type": "string" },
          "updatedAt": { "type": "string" }
        }
      },
      "CartItemDto": {
        "type": "object",
        "properties": {
          "productId": { "type": "string" },
          "productName": { "type": "string" },
          "quantity": { "type": "integer" },
          "priceSnapshot": { "type": "string" },
          "imageUrl": { "type": "string", "nullable": true },
          "isAvailable": { "type": "boolean" }
        }
      },
      "AddressDto": {
        "type": "object",
        "properties": {
          "id": { "type": "string" },
          "userId": { "type": "string" },
          "city": { "type": "string" },
          "street": { "type": "string" },
          "house": { "type": "string" },
          "apartment": { "type": "string" },
          "comment": { "type": "string", "nullable": true }
        }
      },
      "PaymentDto": {
        "type": "object",
        "properties": {
          "id": { "type": "string" },
          "orderId": { "type": "string" },
          "method": { "type": "string", "enum": ["CARD", "SBP", "ON_DELIVERY"] },
          "status": { "type": "string", "enum": ["PENDING", "AUTHORIZED", "CAPTURED", "FAILED", "REFUNDED", "CANCELLED"] },
          "amount": { "type": "string" },
          "transactionId": { "type": "string", "nullable": true }
        }
      },
      "ReviewDto": {
        "type": "object",
        "properties": {
          "id": { "type": "string" },
          "userId": { "type": "string" },
          "authorName": { "type": "string" },
          "productId": { "type": "string" },
          "rating": { "type": "integer", "minimum": 1, "maximum": 5 },
          "text": { "type": "string" },
          "createdAt": { "type": "string" }
        }
      },
      "CategoryDto": {
        "type": "object",
        "properties": {
          "id": { "type": "string" },
          "name": { "type": "string" },
          "parentId": { "type": "string", "nullable": true },
          "iconUrl": { "type": "string" },
          "sortOrder": { "type": "integer" }
        }
      },
      "CreateOrderRequest": {
        "type": "object",
        "required": ["deliveryAddressId", "paymentMethod"],
        "properties": {
          "deliveryAddressId": { "type": "string" },
          "paymentMethod": { "type": "string", "enum": ["CARD", "SBP", "ON_DELIVERY"] },
          "comment": { "type": "string", "nullable": true }
        }
      },
      "AddCartItemRequest": {
        "type": "object",
        "required": ["productId", "quantity"],
        "properties": {
          "productId": { "type": "string" },
          "quantity": { "type": "integer", "minimum": 1 }
        }
      },
      "UpdateCartItemRequest": {
        "type": "object",
        "required": ["quantity"],
        "properties": {
          "quantity": { "type": "integer", "minimum": 0 }
        }
      },
      "CreateReviewRequest": {
        "type": "object",
        "required": ["rating", "text"],
        "properties": {
          "rating": { "type": "integer", "minimum": 1, "maximum": 5 },
          "text": { "type": "string" }
        }
      },
      "UpsertAddressRequest": {
        "type": "object",
        "required": ["city", "street", "house"],
        "properties": {
          "city": { "type": "string" },
          "street": { "type": "string" },
          "house": { "type": "string" },
          "apartment": { "type": "string" },
          "comment": { "type": "string", "nullable": true }
        }
      },
      "OrderStatusTransitionRequest": {
        "type": "object",
        "required": ["status"],
        "properties": {
          "status": { "type": "string", "enum": ["PAID", "ASSEMBLING", "DELIVERING", "COMPLETED"] }
        }
      },
      "PageResponse": {
        "type": "object",
        "properties": {
          "items": { "type": "array", "items": {} },
          "page": { "type": "integer" },
          "size": { "type": "integer" },
          "totalPages": { "type": "integer" },
          "totalItems": { "type": "integer" }
        }
      }
    }
  },
  "paths": {
    "/auth/register": {
      "post": {
        "summary": "Register user",
        "tags": ["Auth"],
        "requestBody": { "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/RegisterRequest" } } } },
        "responses": { "201": { "description": "Created", "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/TokenResponse" } } } }, "400": { "description": "Bad Request" }, "409": { "description": "Conflict" } }
      }
    },
    "/auth/login": {
      "post": {
        "summary": "Login",
        "tags": ["Auth"],
        "requestBody": { "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/LoginRequest" } } } },
        "responses": { "200": { "description": "OK", "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/TokenResponse" } } } }, "401": { "description": "Unauthorized" } }
      }
    },
    "/auth/refresh": { "post": { "summary": "Refresh token", "tags": ["Auth"], "responses": { "200": { "description": "OK" }, "401": { "description": "Unauthorized" } } } },
    "/auth/logout": { "post": { "summary": "Logout", "tags": ["Auth"], "responses": { "204": { "description": "No Content" }, "401": { "description": "Unauthorized" } } } },
    "/auth/session": { "get": { "summary": "Get session", "tags": ["Auth"], "responses": { "200": { "description": "OK" }, "401": { "description": "Unauthorized" } } } },
    "/auth/pin": {
      "post": { "summary": "Set PIN", "tags": ["PIN"], "responses": { "201": { "description": "Created" }, "400": { "description": "Bad Request" } } },
      "put": { "summary": "Change PIN", "tags": ["PIN"], "responses": { "204": { "description": "No Content" }, "401": { "description": "Unauthorized" } } },
      "delete": { "summary": "Delete PIN", "tags": ["PIN"], "parameters": [{ "name": "deviceId", "in": "query", "required": true, "schema": { "type": "string" } }], "responses": { "204": { "description": "No Content" }, "400": { "description": "Bad Request" } } }
    },
    "/auth/pin/login": { "post": { "summary": "Login by PIN", "tags": ["PIN"], "responses": { "200": { "description": "OK" }, "401": { "description": "Unauthorized" }, "423": { "description": "Locked" } } } },
    "/auth/pin/devices": { "get": { "summary": "List PIN devices", "tags": ["PIN"], "responses": { "200": { "description": "OK" } } } },
    "/auth/pin/devices/{deviceId}": { "delete": { "summary": "Delete PIN device", "tags": ["PIN"], "responses": { "204": { "description": "No Content" }, "401": { "description": "Unauthorized" } } } },
    "/users/me": {
      "get": { "summary": "Get profile", "tags": ["Users"], "responses": { "200": { "description": "OK", "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/UserDto" } } } }, "401": { "description": "Unauthorized" } } },
      "put": { "summary": "Update profile", "tags": ["Users"], "responses": { "200": { "description": "OK" }, "400": { "description": "Bad Request" } } }
    },
    "/users/me/avatar": { "put": { "summary": "Upload avatar", "tags": ["Users"], "responses": { "200": { "description": "OK" }, "400": { "description": "Bad Request" }, "413": { "description": "Payload Too Large" } } } },
    "/users/me/change-password": { "post": { "summary": "Change password", "tags": ["Users"], "responses": { "204": { "description": "No Content" }, "400": { "description": "Bad Request" } } } },
    "/categories": { "get": { "summary": "List categories", "tags": ["Catalog"], "responses": { "200": { "description": "OK", "content": { "application/json": { "schema": { "type": "array", "items": { "${'\$'}ref": "#/components/schemas/CategoryDto" } } } } } } } },
    "/categories/{id}": { "get": { "summary": "Get category", "tags": ["Catalog"], "responses": { "200": { "description": "OK" }, "404": { "description": "Not Found" } } } },
    "/categories/{id}/children": { "get": { "summary": "List child categories", "tags": ["Catalog"], "responses": { "200": { "description": "OK" } } } },
    "/products": { "get": { "summary": "List products", "tags": ["Catalog"], "parameters": [{ "name": "page", "in": "query", "schema": { "type": "integer" } }, { "name": "size", "in": "query", "schema": { "type": "integer" } }, { "name": "categoryId", "in": "query", "schema": { "type": "string" } }], "responses": { "200": { "description": "OK" } } } },
    "/products/{id}": { "get": { "summary": "Get product", "tags": ["Catalog"], "responses": { "200": { "description": "OK" }, "404": { "description": "Not Found" } } } },
    "/products/search": { "get": { "summary": "Search products", "description": "Search is implemented via PostgreSQL FTS (tsvector + pg_trgm), not OpenSearch. See docs/api-deviations.md.", "tags": ["Catalog"], "parameters": [{ "name": "q", "in": "query", "schema": { "type": "string" } }, { "name": "categoryId", "in": "query", "schema": { "type": "string" } }, { "name": "priceMin", "in": "query", "schema": { "type": "number" } }, { "name": "priceMax", "in": "query", "schema": { "type": "number" } }], "responses": { "200": { "description": "OK" } } } },
    "/products/popular": { "get": { "summary": "Popular products", "tags": ["Catalog"], "parameters": [{ "name": "limit", "in": "query", "schema": { "type": "integer" } }], "responses": { "200": { "description": "OK" } } } },
    "/products/{id}/reviews": { "post": { "summary": "Create review", "tags": ["Reviews"], "parameters": [{ "name": "id", "in": "path", "required": true, "schema": { "type": "string" } }], "requestBody": { "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/CreateReviewRequest" } } } }, "responses": { "201": { "description": "Created" }, "400": { "description": "Bad Request" }, "409": { "description": "Conflict" } } } },
    "/products/{id}/stock": { "patch": { "summary": "Patch product stock (admin)", "tags": ["Admin"], "responses": { "200": { "description": "OK" }, "403": { "description": "Forbidden" }, "404": { "description": "Not Found" } } } },
    "/cart": {
      "get": { "summary": "Get cart", "tags": ["Cart"], "responses": { "200": { "description": "OK", "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/CartDto" } } } } } },
      "delete": { "summary": "Clear cart", "tags": ["Cart"], "responses": { "204": { "description": "No Content" } } }
    },
    "/cart/items": { "post": { "summary": "Add item to cart", "tags": ["Cart"], "requestBody": { "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/AddCartItemRequest" } } } }, "responses": { "200": { "description": "OK" }, "400": { "description": "Bad Request" }, "409": { "description": "Conflict" } } } },
    "/cart/items/{productId}": {
      "patch": { "summary": "Update cart item quantity", "tags": ["Cart"], "requestBody": { "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/UpdateCartItemRequest" } } } }, "responses": { "200": { "description": "OK" }, "400": { "description": "Bad Request" }, "409": { "description": "Conflict" } } },
      "delete": { "summary": "Remove item from cart", "tags": ["Cart"], "responses": { "200": { "description": "OK" } } }
    },
    "/orders": {
      "post": { "summary": "Create order", "tags": ["Orders"], "parameters": [{ "name": "Idempotency-Key", "in": "header", "schema": { "type": "string" } }], "requestBody": { "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/CreateOrderRequest" } } } }, "responses": { "201": { "description": "Created" }, "400": { "description": "Bad Request" } } },
      "get": { "summary": "List orders", "tags": ["Orders"], "parameters": [{ "name": "page", "in": "query", "schema": { "type": "integer" } }, { "name": "size", "in": "query", "schema": { "type": "integer" } }, { "name": "status", "in": "query", "schema": { "type": "string" } }], "responses": { "200": { "description": "OK" } } }
    },
    "/orders/{id}": { "get": { "summary": "Get order", "tags": ["Orders"], "responses": { "200": { "description": "OK" }, "403": { "description": "Forbidden" }, "404": { "description": "Not Found" } } } },
    "/orders/{id}/cancel": { "post": { "summary": "Cancel order", "tags": ["Orders"], "responses": { "200": { "description": "OK" }, "403": { "description": "Forbidden" }, "404": { "description": "Not Found" }, "409": { "description": "Conflict" } } } },
    "/orders/{id}/status": { "post": { "summary": "Transition order status (admin)", "tags": ["Orders"], "requestBody": { "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/OrderStatusTransitionRequest" } } } }, "responses": { "200": { "description": "OK" }, "403": { "description": "Forbidden" }, "409": { "description": "Conflict" } } } },
    "/addresses": {
      "get": { "summary": "List addresses", "tags": ["Addresses"], "responses": { "200": { "description": "OK" } } },
      "post": { "summary": "Create address", "tags": ["Addresses"], "requestBody": { "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/UpsertAddressRequest" } } } }, "responses": { "201": { "description": "Created" }, "400": { "description": "Bad Request" } } }
    },
    "/addresses/{id}": {
      "put": { "summary": "Update address", "tags": ["Addresses"], "requestBody": { "content": { "application/json": { "schema": { "${'\$'}ref": "#/components/schemas/UpsertAddressRequest" } } } }, "responses": { "200": { "description": "OK" }, "403": { "description": "Forbidden" }, "404": { "description": "Not Found" } } },
      "delete": { "summary": "Delete address", "tags": ["Addresses"], "responses": { "204": { "description": "No Content" }, "403": { "description": "Forbidden" } } }
    },
    "/reviews/{id}": { "delete": { "summary": "Delete review", "tags": ["Reviews"], "responses": { "204": { "description": "No Content" }, "403": { "description": "Forbidden" } } } },
    "/payments/{id}": { "get": { "summary": "Get payment", "tags": ["Payments"], "responses": { "200": { "description": "OK" }, "403": { "description": "Forbidden" }, "404": { "description": "Not Found" } } } },
    "/payments/{id}/confirm": { "post": { "summary": "Confirm payment", "tags": ["Payments"], "responses": { "200": { "description": "OK" }, "404": { "description": "Not Found" }, "409": { "description": "Conflict" } } } },
    "/payments/{id}/refund": { "post": { "summary": "Refund payment", "tags": ["Payments"], "responses": { "200": { "description": "OK" }, "404": { "description": "Not Found" }, "409": { "description": "Conflict" } } } },
    "/payments/webhook": { "post": { "summary": "Payment webhook", "tags": ["Payments"], "responses": { "204": { "description": "No Content" }, "409": { "description": "Conflict" } } } }
  }
}
""".trimIndent()
