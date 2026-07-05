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
    val store = ShopStore(BackendStateStore.fromEnvironment(appJson))
    val accessLog = AccessLog(System.getenv("ACCESS_LOG_PATH"))

    install(ContentNegotiation) {
        json(appJson)
    }
    install(CallLogging)
    install(CORS) {
        anyHost()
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

    fun write(method: String, uri: String, status: Int, durationMs: Long, userAgent: String?) {
        val target = path ?: return
        runCatching {
            target.parent?.let { parent ->
                if (!Files.exists(parent)) {
                    Files.createDirectories(parent)
                }
            }
            Files.writeString(
                target,
                """{"time":"${now()}","method":"${json(method)}","uri":"${json(uri)}","status":$status,"durationMs":$durationMs,"userAgent":"${json(userAgent.orEmpty())}"}""" + "\n",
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
    val productPng: ByteArray by lazy {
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
            output.toByteArray()
        }
    }
}
