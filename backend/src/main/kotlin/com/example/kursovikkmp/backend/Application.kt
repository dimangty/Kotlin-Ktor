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
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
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

    install(ContentNegotiation) {
        json(appJson)
    }
    install(CallLogging)
    install(CORS) {
        val allowedOrigins = System.getenv("ALLOWED_ORIGINS")?.takeIf { it.isNotBlank() }
        if (allowedOrigins != null) {
            allowedOrigins.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { allowHost(it) }
        } else {
            anyHost()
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
            call.respondBytes(MockImages.productPng, ContentType.Image.PNG)
        }
        get("/uploads/{path...}") {
            val requestPath = call.parameters.getAll("path")?.joinToString("/") ?: ""
            val uploadsRoot = Path.of(System.getenv("UPLOADS_DIR") ?: "uploads").toAbsolutePath().normalize()
            val file = uploadsRoot.resolve(requestPath).toAbsolutePath().normalize()
            if (!file.startsWith(uploadsRoot) || !Files.exists(file) || !Files.isRegularFile(file)) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            val contentType = when (file.toString().substringAfterLast('.').lowercase()) {
                "png" -> ContentType.Image.PNG
                "jpg", "jpeg" -> ContentType.Image.JPEG
                "gif" -> ContentType.Image.GIF
                else -> ContentType.Application.OctetStream
            }
            call.respondBytes(Files.readAllBytes(file), contentType)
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

internal fun now(): String = Instant.now().toString()

internal fun json(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")

private object MockImages {
    // L10: Статичный PNG как fallback, если java.awt недоступен (slim JRE без fontconfig).
    // Минимальный 1x1 серый пиксель PNG.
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

    val productPng: ByteArray by lazy {
        runCatching { generateProductPng() }.getOrElse {
            System.err.println("java.awt image generation failed, using fallback PNG: ${it.message}")
            fallbackPng
        }
    }

    private fun generateProductPng(): ByteArray {
        val image = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.paint = GradientPaint(0f, 0f, Color(0xF4F7FA), 640f, 480f, Color(0xDDE7F0))
            graphics.fillRect(0, 0, 640, 480)
            graphics.color = Color(0x2F6F73)
            graphics.fillRoundRect(96, 84, 448, 312, 36, 36)
            graphics.color = Color(0xE9F5F2)
            graphics.fillOval(230, 122, 180, 180)
            graphics.color = Color(0x19464A)
            graphics.font = Font(Font.SANS_SERIF, Font.BOLD, 42)
            graphics.drawString("ShopKMP", 218, 356)
            graphics.font = Font(Font.SANS_SERIF, Font.PLAIN, 24)
            graphics.drawString("mock product image", 210, 390)
        } finally {
            graphics.dispose()
        }
        ByteArrayOutputStream().use { output ->
            ImageIO.write(image, "png", output)
            return output.toByteArray()
        }
    }
}
