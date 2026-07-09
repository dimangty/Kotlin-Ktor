package com.example.kursovikkmp.backend

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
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
import kotlinx.serialization.json.Json
import kotlinx.coroutines.runBlocking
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
import java.util.UUID
import javax.imageio.ImageIO

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        module()
    }.start(wait = true)
}

fun Application.module() {
    val appJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    // Инициализация PostgreSQL через HikariCP + Flyway-миграции.
    // Если БД не настроена — работает в in-memory режиме (для тестов/local).
    DatabaseFactory.init()
    val store = ShopStore()
    val accessLog = AccessLog(System.getenv("ACCESS_LOG_PATH"))

    val orderExpiryMinutes = System.getenv("ORDER_EXPIRY_MINUTES")?.toIntOrNull() ?: 15
    val expiryIntervalMs = 60_000L
    java.util.Timer("ExpiredOrderCleanup", true).apply {
        scheduleAtFixedRate(
            object : java.util.TimerTask() {
                override fun run() {
                    runCatching {
                        runBlocking { store.cancelExpiredOrders(orderExpiryMinutes) }
                    }.onFailure { error ->
                        System.err.println("Expired order cleanup failed: ${error.message}")
                    }
                }
            },
            expiryIntervalMs,
            expiryIntervalMs,
        )
    }

    val webhookCleanupIntervalMs = 300_000L
    val webhookTtlSeconds = 360L
    java.util.Timer("WebhookCleanup", true).apply {
        scheduleAtFixedRate(
            object : java.util.TimerTask() {
                override fun run() {
                    runCatching {
                        runBlocking { store.cleanupExpiredWebhooks(webhookTtlSeconds) }
                    }.onFailure { error ->
                        System.err.println("Webhook cleanup failed: ${error.message}")
                    }
                }
            },
            webhookCleanupIntervalMs,
            webhookCleanupIntervalMs,
        )
    }

    install(ContentNegotiation) {
        json(appJson)
    }
    install(CallLogging)
    install(CORS) {
        val corsAllowAll = System.getenv("CORS_ALLOW_ALL")?.equals("true", ignoreCase = true) == true
        val allowedOrigins = System.getenv("ALLOWED_ORIGINS")?.takeIf { it.isNotBlank() }
        if (corsAllowAll) {
            anyHost()
        } else if (allowedOrigins != null) {
            allowedOrigins.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { allowHost(it) }
        }
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Put)
    }
    install(StatusPages) {
        exception<ApiException> { call, cause ->
            call.respondError(cause.status, cause.code, cause.message, cause.details)
        }
        // Некорректное/невалидное тело запроса (в т.ч. ошибки десериализации) — это 400, а не 500.
        exception<BadRequestException> { call, _ ->
            call.respondError(HttpStatusCode.BadRequest, "BAD_REQUEST", "Malformed or invalid request")
        }
        exception<Throwable> { call, cause ->
            // Детали внутренней ошибки пишем в лог, но не отдаём клиенту.
            call.application.environment.log.error("Unhandled error while processing ${call.request.uri}", cause)
            call.respondError(HttpStatusCode.InternalServerError, "INTERNAL_ERROR", "Internal error")
        }
    }
    intercept(ApplicationCallPipeline.Monitoring) {
        val startedAt = System.currentTimeMillis()
        try {
            proceed()
        } finally {
            accessLog.write(
                method = call.request.httpMethod.value,
                uri = call.request.uri,
                status = call.response.status()?.value ?: HttpStatusCode.OK.value,
                durationMs = System.currentTimeMillis() - startedAt,
                userAgent = call.request.headers[HttpHeaders.UserAgent],
            )
        }
    }

    routing {
        get("/health") {
            call.respond(mapOf("status" to "UP", "service" to "ShopKMP backend", "time" to now()))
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
            val uploadsRoot = Path.of(System.getenv("UPLOADS_DIR") ?: "uploads").toAbsolutePath().normalize()
            val file = uploadsRoot.resolve(requestPath).toAbsolutePath().normalize()
            if (!file.startsWith(uploadsRoot) || !Files.exists(file) || !Files.isRegularFile(file)) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            call.respondFile(file.toFile())
        }
        get("/swagger") {
            call.respondText(swaggerUiHtml, io.ktor.http.ContentType.Text.Html)
        }
        get("/openapi.json") {
            call.respondText(openApiSpecJson, io.ktor.http.ContentType.Application.Json)
        }

        route("/api/v1") {
            authRoutes(store)
            userRoutes(store)
            categoryRoutes(store)
            productRoutes(store)
            cartRoutes(store)
            orderRoutes(store)
            addressRoutes(store)
            paymentRoutes(store)
            reviewRoutes(store)
        }
    }
}

private class AccessLog(path: String?) {
    private val path: Path? = path?.let(Path::of)
    private val logQueue = java.util.concurrent.LinkedBlockingQueue<String>(10_000)
    private val writerThread: Thread?

    init {
        writerThread = if (path != null) {
            Thread({
                while (true) {
                    val entries = mutableListOf<String>()
                    val head = logQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (head != null) entries.add(head) else continue
                    logQueue.drainTo(entries, 99)
                    flushEntries(entries)
                }
            }, "AccessLog-writer").apply { isDaemon = true; start() }
        } else {
            null
        }
    }

    fun write(method: String, uri: String, status: Int, durationMs: Long, userAgent: String?) {
        if (path == null || writerThread == null) return
        val timestamp = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString()
        val entry = """{"time":"$timestamp","method":"${json(method)}","uri":"${json(uri)}","status":$status,"durationMs":$durationMs,"userAgent":"${json(userAgent.orEmpty())}"}""" + "\n"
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
    respond(status, ApiErrorResponse(ApiError(code, message, uuid(), details)))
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

internal fun json(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")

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
    <link rel="stylesheet" href="https://cdn.jsdelivr.net/npm/swagger-ui-dist@5/swagger-ui.css">
</head>
<body>
    <div id="swagger-ui"></div>
    <script src="https://cdn.jsdelivr.net/npm/swagger-ui-dist@5/swagger-ui-bundle.js"></script>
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
  "paths": {
    "/auth/register": { "post": { "summary": "Register user", "tags": ["Auth"] } },
    "/auth/login": { "post": { "summary": "Login", "tags": ["Auth"] } },
    "/auth/refresh": { "post": { "summary": "Refresh token", "tags": ["Auth"] } },
    "/auth/logout": { "post": { "summary": "Logout", "tags": ["Auth"] } },
    "/auth/session": { "get": { "summary": "Get session", "tags": ["Auth"] } },
    "/auth/pin": { "post": { "summary": "Set PIN", "tags": ["PIN"] } },
    "/auth/pin/login": { "post": { "summary": "Login by PIN", "tags": ["PIN"] } },
    "/auth/pin/devices": { "get": { "summary": "List PIN devices", "tags": ["PIN"] } },
    "/users/me": { "get": { "summary": "Get profile", "tags": ["Users"] }, "put": { "summary": "Update profile", "tags": ["Users"] } },
    "/users/me/avatar": { "put": { "summary": "Upload avatar", "tags": ["Users"] } },
    "/users/me/change-password": { "post": { "summary": "Change password", "tags": ["Users"] } },
    "/categories": { "get": { "summary": "List categories", "tags": ["Catalog"] } },
    "/products": { "get": { "summary": "List products", "tags": ["Catalog"] } },
    "/products/search": { "get": { "summary": "Search products", "tags": ["Catalog"] } },
    "/products/popular": { "get": { "summary": "Popular products", "tags": ["Catalog"] } },
    "/cart": { "get": { "summary": "Get cart", "tags": ["Cart"] } },
    "/orders": { "post": { "summary": "Create order", "tags": ["Orders"] }, "get": { "summary": "List orders", "tags": ["Orders"] } },
    "/orders/{id}/status": { "post": { "summary": "Transition order status (admin)", "tags": ["Orders"] } },
    "/addresses": { "get": { "summary": "List addresses", "tags": ["Addresses"] }, "post": { "summary": "Create address", "tags": ["Addresses"] } },
    "/reviews/{id}": { "delete": { "summary": "Delete review", "tags": ["Reviews"] } },
    "/payments/webhook": { "post": { "summary": "Payment webhook", "tags": ["Payments"] } }
  }
}
""".trimIndent()
