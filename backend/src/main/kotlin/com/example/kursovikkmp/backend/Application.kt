package com.example.kursovikkmp.backend

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import org.slf4j.LoggerFactory
import org.slf4j.MDC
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
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import com.auth0.jwk.JwkProviderBuilder
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

private val logger = LoggerFactory.getLogger("com.example.kursovikkmp.backend.Application")

/**
 * Точка входа backend-приложения ShopKMP.
 * Поднимает встроенный сервер Netty на порту из переменной окружения PORT (по умолчанию 8080)
 * и блокирует поток до остановки сервера.
 */
fun main() {
    System.setProperty("java.awt.headless", "true")
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        module()
    }.start(wait = true)
}

/** Ключ атрибута запроса, в котором хранится traceId для сквозной трассировки логов и ошибок. */
internal val TraceIdKey = AttributeKey<String>("TraceId")

/** Спецификация OpenAPI, загружаемая из ресурсов один раз при первом обращении. */
internal val openApiSpecJson: String by lazy {
    object {}.javaClass.classLoader.getResourceAsStream("openapi.json")?.bufferedReader()?.use { it.readText() }
        ?: error("openapi.json not found in resources")
}

/** HTML-страница Swagger UI, загружаемая из ресурсов один раз при первом обращении. */
internal val swaggerUiHtml: String by lazy {
    object {}.javaClass.classLoader.getResourceAsStream("swagger-ui.html")?.bufferedReader()?.use { it.readText() }
        ?: error("swagger-ui.html not found in resources")
}

/**
 * Главный модуль Ktor-приложения: инициализация БД и сервисов, установка плагинов
 * (CORS, аутентификация, обработка ошибок, логирование), запуск фоновых задач
 * и регистрация всех маршрутов API.
 */
fun Application.module() {
    // Общие настройки сериализации JSON: игнорируем неизвестные поля,
    // сериализуем значения по умолчанию, null-поля опускаем.
    val appJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    val appConfig = AppConfig.fromEnvironment()
    DatabaseFactory.init(appConfig)
    // Keycloak подключается опционально: если KEYCLOAK_URL не задан,
    // используется локальный TokenService (HS256) — режим для тестов и разработки.
    val keycloak = KeycloakAuthBackend.fromEnvironment()
    val sessions = TokenService()
    val paymentGateway = MockPaymentGatewayClient()
    val userService = UserService(keycloak, appConfig, sessions)
    val catalogService = CatalogService()
    val orderService = OrderService(paymentGateway)
    val paymentService = PaymentService(orderService, paymentGateway)
    val cartService = CartService()
    val addressService = AddressService()
    val reviewService = ReviewService()
    val searchService = SearchService(catalogService, OpenSearchClient.instance)
    val accessLog = AccessLog(System.getenv("ACCESS_LOG_PATH"))
    val adminAuditLog = AdminAuditLog(System.getenv("ADMIN_AUDIT_LOG_PATH"))

    // Scope для фоновых задач: SupervisorJob не даёт падению одной корутины отменить остальные.
    val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // При остановке приложения отменяем фоновые задачи и закрываем файловые логи.
    environment.monitor.subscribe(ApplicationStopping) {
        backgroundScope.cancel()
        accessLog.close()
        adminAuditLog.close()
    }
    val orderExpiryMinutes = System.getenv("ORDER_EXPIRY_MINUTES")?.toIntOrNull() ?: 15
    val orderAuthorizedExpiryMinutes = System.getenv("ORDER_AUTHORIZED_EXPIRY_MINUTES")?.toIntOrNull() ?: 120

    // Фоновая инициализация OpenSearch: создаём индекс и заполняем его товарами,
    // если он пуст. Ошибка не критична — поиск переключится на PostgreSQL FTS.
    backgroundScope.launch {
        runCatching {
            val client = OpenSearchClient.instance
            client.ensureIndex()
            if (client.isIndexEmpty() == true) {
                catalogService.bulkIndexToOpenSearch()
            }
        }.onFailure {
            logger.warn("OpenSearch initialization failed: ${it.message}", it)
        }
    }
    // Периодическая отмена просроченных заказов (PENDING_PAYMENT / AUTHORIZED).
    backgroundScope.launch {
        while (isActive) {
            runCatching { orderService.cancelExpiredOrders(orderExpiryMinutes, orderAuthorizedExpiryMinutes) }
                .onFailure { logger.error("Expired order cleanup failed: ${it.message}", it) }
            delay(AppConstants.ORDER_EXPIRY_INTERVAL_MS)
        }
    }

    // Периодическая очистка записей об обработанных вебхуках (защита от повторов имеет TTL).
    backgroundScope.launch {
        while (isActive) {
            runCatching { paymentService.cleanupExpiredWebhooks(AppConstants.WEBHOOK_TTL_SECONDS) }
                .onFailure { logger.error("Webhook cleanup failed: ${it.message}", it) }
            delay(AppConstants.WEBHOOK_CLEANUP_INTERVAL_MS)
        }
    }

    // Периодическая очистка устаревших ключей идемпотентности создания заказов.
    backgroundScope.launch {
        while (isActive) {
            runCatching { orderService.cleanupExpiredIdempotencyKeys(AppConstants.IDEMPOTENCY_TTL_SECONDS) }
                .onFailure { logger.error("Idempotency key cleanup failed: ${it.message}", it) }
            delay(AppConstants.IDEMPOTENCY_CLEANUP_INTERVAL_MS)
        }
    }

    install(CallLogging)
    install(ContentNegotiation) {
        json(appJson)
    }
    // CORS: список разрешённых источников берётся из ALLOWED_ORIGINS;
    // anyHost() допускается только в окружениях local/test.
    install(CORS) {
        val appEnv = (System.getenv("APP_ENV") ?: System.getProperty("app.env") ?: "").trim().lowercase()
        val corsAllowAll = System.getenv("CORS_ALLOW_ALL")?.equals("true", ignoreCase = true) == true
            || System.getProperty("cors.allow.all") == "true"
        val allowedOrigins = System.getenv("ALLOWED_ORIGINS")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("allowed.origins")?.takeIf { it.isNotBlank() }
        if (corsAllowAll) {
            if (appEnv != "local" && appEnv != "test") {
                logger.error("CORS_ALLOW_ALL=true is only permitted when APP_ENV=local|test (current: '$appEnv'). Refusing to enable anyHost().")
            } else {
                logger.warn("CORS anyHost() enabled (APP_ENV=$appEnv). Not for production use.")
                anyHost()
            }
        }
        if (allowedOrigins != null && !corsAllowAll) {
            allowedOrigins.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { origin ->
                val schemeIndex = origin.indexOf("://")
                if (schemeIndex > 0) {
                    val scheme = origin.substring(0, schemeIndex)
                    val host = origin.substring(schemeIndex + 3)
                    allowHost(host, schemes = listOf(scheme))
                } else {
                    allowHost(origin, schemes = listOf("http", "https"))
                }
            }
        }
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Put)
    }
    // Проверка JWT от Keycloak: подпись валидируется по ключам JWKS (кэш 24 часа),
    // токен принимается, если clientId присутствует в audience либо в claim "azp".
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
    // Ограничение частоты запросов к чувствительным auth-эндпоинтам
    // (регистрация, вход, refresh, PIN, смена пароля) — защита от перебора.
    val authRateLimiter = AuthRateLimiter()
    if (appConfig.rateLimitEnabled) {
        intercept(ApplicationCallPipeline.Call) {
            val path = call.request.uri.removePrefix("/api/v1")
            if (path.startsWith("/auth/pin/devices")) {
                // pass through – GET /auth/pin/devices is not rate-limited
            } else if (path.startsWith("/auth/register") || path.startsWith("/auth/login") ||
                path.startsWith("/auth/refresh") || path.startsWith("/auth/pin") ||
                path.startsWith("/users/me/change-password")) {
                if (!authRateLimiter.allow(call)) {
                    throw ApiException(HttpStatusCode(429, "Too Many Requests"), "RATE_LIMIT_EXCEEDED", "Too many requests, please try later")
                }
            }
        }
    }
    // Единый формат ошибок API: любое исключение превращается в JSON с кодом,
    // сообщением и traceId; необработанные исключения не раскрывают деталей клиенту.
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
    // Каждому запросу присваивается traceId (попадает в MDC и access-лог),
    // после обработки в access-лог пишется строка с методом, URI, статусом и длительностью.
    intercept(ApplicationCallPipeline.Monitoring) {
        val startedAt = System.currentTimeMillis()
        val traceId = uuid()
        call.attributes.put(TraceIdKey, traceId)
        MDC.put("traceId", traceId)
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
            MDC.remove("traceId")
        }
    }

    routing {
        // Liveness-проверка: сервис запущен и отвечает.
        get("/health") {
            call.respond(mapOf("status" to "UP", "service" to "ShopKMP backend", "time" to now()))
        }
        // Readiness-проверка: дополнительно проверяет доступность базы данных.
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
        // Мок-изображения товаров: PNG генерируется на лету по имени файла.
        // Имя проверяется на попытки выхода за пределы каталога (path traversal).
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
        // Публичная раздача загруженных файлов. Каталог users/ исключён —
        // пользовательские файлы доступны только через защищённый маршрут ниже.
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
        // Файлы пользователей (например, аватары) требуют аутентификации:
        // доступ есть только у владельца файла и администратора.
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
                    val isAdmin = "admin" in extractRolesFromJWTPrincipal(principal)
                    serveUserUpload(call, userId, isAdmin)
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
                val user = runCatching { userService.userByAccessToken(token) }.getOrNull()
                    ?: run {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@get
                    }
                serveUserUpload(call, user.id, user.isAdmin)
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

        // Все маршруты API версии v1. Защищённая часть оборачивается
        // в authenticate("keycloak-jwt") только при настроенном Keycloak.
        route("/api/v1") {
            authPublicRoutes(userService)
            if (keycloak != null) {
                authenticate("keycloak-jwt") {
                    protectedApi(userService, catalogService, orderService, cartService, paymentService, addressService, reviewService, searchService, adminAuditLog)
                }
            } else {
                protectedApi(userService, catalogService, orderService, cartService, paymentService, addressService, reviewService, searchService, adminAuditLog)
            }
            categoryRoutes(catalogService)
            productPublicRoutes(catalogService, searchService, reviewService)
            paymentPublicRoutes(paymentService, appConfig)
        }
    }
}

/** Регистрирует все маршруты, требующие аутентифицированного пользователя. */
private fun Route.protectedApi(
    userService: UserService,
    catalogService: CatalogService,
    orderService: OrderService,
    cartService: CartService,
    paymentService: PaymentService,
    addressService: AddressService,
    reviewService: ReviewService,
    searchService: SearchService,
    adminAuditLog: AdminAuditLog,
) {
    authProtectedRoutes(userService)
    userRoutes(userService)
    productProtectedRoutes(userService, catalogService, reviewService, adminAuditLog)
    cartRoutes(userService, cartService)
    orderRoutes(userService, orderService, adminAuditLog)
    addressRoutes(userService, addressService)
    paymentProtectedRoutes(userService, paymentService, adminAuditLog)
    reviewRoutes(userService, reviewService)
}

/** Отправляет клиенту ошибку в едином формате [ApiErrorResponse] с traceId текущего запроса. */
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

/** Генерирует новый случайный UUID в строковом виде. */
internal fun uuid(): String = UUID.randomUUID().toString()

/** Текущее время в ISO-8601 с точностью до миллисекунд (единый формат меток времени API). */
internal fun now(): String = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString()

/** Текущее время как [Instant], усечённое до миллисекунд — для записи в БД. */
internal fun nowInstant(): Instant = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)

/**
 * Отдаёт файл из каталога uploads/users с проверкой прав:
 * первый сегмент пути должен совпадать с id пользователя, иначе нужна роль admin.
 * Путь нормализуется для защиты от выхода за пределы каталога загрузок.
 */
private suspend fun serveUserUpload(call: ApplicationCall, userId: String, isAdmin: Boolean) {
    val requestPath = call.parameters.getAll("path")?.joinToString("/") ?: ""
    val pathUserId = requestPath.substringBefore('/')
    if (pathUserId != userId && !isAdmin) {
        call.respond(HttpStatusCode.Forbidden)
        return
    }
    val uploadsRoot = Path.of(System.getenv("UPLOADS_DIR") ?: "uploads").toAbsolutePath().normalize()
    val file = uploadsRoot.resolve("users/$requestPath").toAbsolutePath().normalize()
    if (!file.startsWith(uploadsRoot) || !Files.exists(file) || !Files.isRegularFile(file)) {
        call.respond(HttpStatusCode.NotFound)
        return
    }
    call.respondFile(file.toFile())
}
