package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/**
 * Сервис пользователей: регистрация, вход (пароль/PIN), профиль, смена пароля,
 * управление PIN-кодами устройств. Работает в двух режимах:
 * через Keycloak (если настроен) или через локальный [TokenService] с паролями в БД.
 */
internal class UserService(
    private val keycloak: KeycloakAuthBackend?,
    private val config: AppConfig,
    private val sessions: TokenService,
) {
    private val logger = LoggerFactory.getLogger(UserService::class.java)
    private val localAuthEnabled = config.authBackend == "local"

    /** Вход по email/паролю. Делегирует Keycloak либо проверяет хеш пароля в локальной БД. */
    suspend fun login(request: LoginRequest): TokenResponse = withContext(Dispatchers.IO) {
        keycloak?.let {
            return@withContext it.login(request, uuid())
        }
        requireConfiguredAuthBackend()
        val user = transaction {
            UsersTable.selectAll().where { UsersTable.email eq request.email.trim().lowercase() }
                .singleOrNull()?.toUserRecord()
                ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        if (!Passwords.verify(request.password, user.passwordHash)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        sessions.issue(user.id).toResponse(user.id)
    }

    /** Обновление пары токенов по refresh-токену. */
    suspend fun refresh(request: RefreshRequest): TokenResponse = withContext(Dispatchers.IO) {
        keycloak?.let { return@withContext it.refresh(request.refreshToken) }
        requireConfiguredAuthBackend()
        val userId = sessions.refresh(request.refreshToken)
        sessions.issue(userId).toResponse(userId)
    }

    /** Выход: с refresh-токеном завершается одна сессия, без него — все сессии пользователя. */
    suspend fun logout(userId: String, refreshToken: String?) = withContext(Dispatchers.IO) {
        val kc = keycloak
        if (kc != null) {
            if (refreshToken != null) {
                kc.logout(refreshToken)
            } else {
                kc.logoutAllSessions(userId)
            }
        } else {
            sessions.logout(userId, refreshToken)
        }
    }

    /**
     * Регистрация нового пользователя. В режиме Keycloak пользователь сначала создаётся там,
     * затем в локальной БД; при любой ошибке созданная запись Keycloak удаляется (компенсация).
     * Первый пользователь с email из списка администраторов получает флаг isAdmin.
     */
    suspend fun register(request: RegisterRequest): TokenResponse = withContext(Dispatchers.IO) {
        validateEmail(request.email)
        validatePhone(request.phone)
        validatePassword(request.password)
        requireConfiguredAuthBackend()
        val email = request.email.trim().lowercase()
        transaction {
            val existing = UsersTable.selectAll().where { UsersTable.email eq email }.singleOrNull()
            if (existing != null) {
                throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
            }
        }
        val kc = keycloak
        if (kc != null) {
            val clientUserId = uuid()
            val realUserId = kc.createKeycloakUser(request, clientUserId)
            try {
                val adminFlag = transaction {
                    isAdminEmail(email) && !anyAdminExistsInDb()
                }
                insertUserHandlingAdminRace(realUserId, email, "", request.fullName.trim(), request.phone.trim(), adminFlag)
            } catch (e: ApiException) {
                runCatching { kc.deleteKeycloakUser(realUserId) }
                    .onFailure { err -> logger.warn("Rollback failed to delete Keycloak user $realUserId: ${err.message}", err) }
                throw e
            } catch (e: Exception) {
                runCatching { kc.deleteKeycloakUser(realUserId) }
                    .onFailure { err -> logger.warn("Rollback failed to delete Keycloak user $realUserId: ${err.message}", err) }
                throw e
            }
            try {
                kc.login(LoginRequest(request.email, request.password), realUserId)
            } catch (e: Exception) {
                runCatching { kc.deleteKeycloakUser(realUserId) }
                    .onFailure { err -> logger.warn("Rollback failed to delete Keycloak user $realUserId: ${err.message}", err) }
                transaction {
                    UsersTable.deleteWhere { UsersTable.id eq uuidFrom(realUserId) }
                }
                throw e
            }
        } else {
            val newUserId = uuid()
            val adminFlag = transaction {
                isAdminEmail(email) && !anyAdminExistsInDb()
            }
            val userId = insertUserHandlingAdminRace(newUserId, email, Passwords.hash(request.password), request.fullName.trim(), request.phone.trim(), adminFlag)
            sessions.issue(userId).toResponse(userId)
        }
    }

    /**
     * Вставка пользователя с обработкой гонки за роль администратора:
     * уникальный частичный индекс в БД допускает только одного администратора,
     * поэтому при нарушении уникальности (SQLSTATE 23505) вставка повторяется с isAdmin=false.
     */
    private fun insertUserHandlingAdminRace(userId: String, email: String, passwordHash: String, fullName: String, phone: String, isAdmin: Boolean): String {
        try {
            transaction {
                insertUser(userId, email, passwordHash, fullName, phone, isAdmin)
            }
            return userId
        } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
            val sqlState = (e.cause as? java.sql.SQLException)?.sqlState
            if (sqlState == "23505") {
                // Конфликт по индексу администратора — повторяем как обычного пользователя;
                // конфликт по email — сообщаем о дубликате.
                if (isAdmin) {
                    return insertUserHandlingAdminRace(userId, email, passwordHash, fullName, phone, false)
                }
                throw ApiException(HttpStatusCode.Conflict, "EMAIL_ALREADY_EXISTS", "Email already exists")
            }
            throw ApiException(HttpStatusCode.InternalServerError, "DB_ERROR", "Unexpected database error: $sqlState")
        }
    }

    private fun insertUser(id: String, email: String, passwordHash: String, fullName: String, phone: String, isAdmin: Boolean) {
        UsersTable.insert {
            it[UsersTable.id] = uuidFrom(id)
            it[UsersTable.email] = email
            it[UsersTable.passwordHash] = passwordHash
            it[UsersTable.fullName] = fullName
            it[UsersTable.phone] = phone
            it[UsersTable.avatarUrl] = null
            it[UsersTable.defaultAddressId] = null
            it[UsersTable.isAdmin] = isAdmin
            it[UsersTable.createdAt] = nowInstant()
        }
    }

    /**
     * Возвращает пользователя по access-токену. В режиме Keycloak дополнительно
     * синхронизирует локальную запись: создаёт её при первом обращении (JIT-провижининг)
     * и подтягивает роль admin из токена в БД.
     */
    suspend fun userByAccessToken(accessToken: String): UserRecord = withContext(Dispatchers.IO) {
        keycloak?.principal(accessToken)?.let { principal ->
            transaction {
                val existing = UsersTable.selectAll().where { UsersTable.id eq uuidFrom(principal.userId) }.singleOrNull()
                if (existing != null) {
                    val isAdminFromToken = principal.roles.contains("admin")
                    val effectiveIsAdmin = isAdminFromToken || existing[UsersTable.isAdmin]
                    if (existing[UsersTable.isAdmin] != effectiveIsAdmin) {
                        UsersTable.update({ UsersTable.id eq uuidFrom(principal.userId) }) {
                            it[UsersTable.isAdmin] = effectiveIsAdmin
                        }
                    }
                    existing.toUserRecord()
                } else {
                    val email = principal.email?.trim()?.lowercase()
                        ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Token email is missing")
                    val isAdmin = principal.roles.contains("admin") ||
                        (isAdminEmail(email) && !anyAdminExistsInDb())
                    val userRecord = UserRecord(
                        id = principal.userId,
                        email = email,
                        passwordHash = "",
                        fullName = principal.fullName.trim(),
                        phone = "",
                        avatarUrl = null,
                        defaultAddressId = null,
                        createdAt = nowInstant(),
                        isAdmin = isAdmin,
                    )
                    try {
                        UsersTable.insert {
                            it[UsersTable.id] = uuidFrom(userRecord.id)
                            it[UsersTable.email] = userRecord.email
                            it[UsersTable.passwordHash] = userRecord.passwordHash
                            it[UsersTable.fullName] = userRecord.fullName
                            it[UsersTable.phone] = userRecord.phone
                            it[UsersTable.avatarUrl] = userRecord.avatarUrl
                            it[UsersTable.defaultAddressId] = null
                            it[UsersTable.isAdmin] = userRecord.isAdmin
                            it[UsersTable.createdAt] = userRecord.createdAt
                        }
                    } catch (insertError: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                        val sqlState = (insertError.cause as? java.sql.SQLException)?.sqlState
                        if (sqlState == "23505" && userRecord.isAdmin) {
                            transaction {
                                UsersTable.insert {
                                    it[UsersTable.id] = uuidFrom(userRecord.id)
                                    it[UsersTable.email] = userRecord.email
                                    it[UsersTable.passwordHash] = userRecord.passwordHash
                                    it[UsersTable.fullName] = userRecord.fullName
                                    it[UsersTable.phone] = userRecord.phone
                                    it[UsersTable.avatarUrl] = userRecord.avatarUrl
                                    it[UsersTable.defaultAddressId] = null
                                    it[UsersTable.isAdmin] = false
                                    it[UsersTable.createdAt] = userRecord.createdAt
                                }
                            }
                        } else {
                            throw insertError
                        }
                    }
                    userRecord
                }
            }
        } ?: run {
            requireConfiguredAuthBackend()
            val userId = sessions.userId(accessToken)
            transaction {
                UsersTable.selectAll().where { UsersTable.id eq uuidFrom(userId) }.singleOrNull()?.toUserRecord()
                    ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "Invalid token")
            }
        }
    }

    suspend fun userById(userId: String): UserRecord = withContext(Dispatchers.IO) {
        transaction { requireUser(userId) }
    }

    suspend fun userDto(userId: String): UserDto = withContext(Dispatchers.IO) {
        transaction { requireUser(userId).toDto() }
    }

    /** Сводка сессии: профиль, признак включённого PIN на устройстве и число позиций в корзине. */
    suspend fun sessionResponse(userId: String, deviceId: String?): SessionResponse = withContext(Dispatchers.IO) {
        transaction {
            val user = requireUser(userId).toDto()
            val pinEnabled = deviceId?.let { did ->
                runCatching { parseUuid(did) }.getOrNull()?.let { uuid ->
                    DevicePinsTable.selectAll().where {
                        (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq uuid)
                    }.singleOrNull() != null
                } ?: false
            } ?: false
            val cartItemsCount = CartItemsTable.selectAll().where {
                CartItemsTable.userId eq uuidFrom(userId)
            }.sumOf { it[CartItemsTable.quantity] }
            SessionResponse(user = user, device = DeviceSessionDto(pinEnabled), cartItemsCount = cartItemsCount)
        }
    }

    /**
     * Обновление профиля (имя, телефон, адрес по умолчанию).
     * Смена email запрещена; адрес по умолчанию должен принадлежать пользователю.
     */
    suspend fun updateProfile(userId: String, request: UpdateProfileRequest): UserDto = withContext(Dispatchers.IO) {
        if (request.email != null) {
            throw ApiException(HttpStatusCode.BadRequest, "EMAIL_CHANGE_NOT_ALLOWED", "Email cannot be changed here")
        }
        validatePhone(request.phone)
        if (request.fullName.trim().isEmpty() || request.fullName.trim().length > 255) {
            throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Full name must be 1-255 characters")
        }
        transaction {
            val current = requireUser(userId)
            request.defaultAddressId?.let { addressId ->
                val address = AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.singleOrNull()
                    ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
                if (address[AddressesTable.userId].toString() != userId) {
                    throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
                }
            }
            UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                it[UsersTable.fullName] = request.fullName.trim()
                it[UsersTable.phone] = request.phone.trim()
                it[UsersTable.defaultAddressId] = request.defaultAddressId?.let(::uuidFrom)
            }
            requireUser(userId).toDto()
        }
    }

    /** Устанавливает URL аватара после проверки, что он указывает на файлы этого пользователя. */
    suspend fun updateAvatar(userId: String, avatarUrl: String): UserDto = withContext(Dispatchers.IO) {
        validateAvatarUrl(avatarUrl, userId)
        transaction {
            UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                it[UsersTable.avatarUrl] = avatarUrl.trim()
            }
            requireUser(userId).toDto()
        }
    }

    /**
     * Смена пароля: старый пароль подтверждается повторным входом,
     * после смены все сессии пользователя завершаются.
     */
    suspend fun changePassword(userId: String, request: ChangePasswordRequest) = withContext(Dispatchers.IO) {
        validatePassword(request.newPassword)
        val user = transaction { requireUser(userId) }
        if (keycloak != null) {
            keycloak.login(LoginRequest(user.email, request.oldPassword), user.id)
            keycloak.changePassword(userId, request.newPassword)
            keycloak.logoutAllSessions(userId)
            return@withContext
        }
        requireConfiguredAuthBackend()
        if (!Passwords.verify(request.oldPassword, user.passwordHash)) {
            throw ApiException(HttpStatusCode.Unauthorized, "INVALID_CREDENTIALS", "Invalid credentials")
        }
        transaction {
            UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                it[UsersTable.passwordHash] = Passwords.hash(request.newPassword)
            }
        }
        sessions.logout(userId, null)
    }

    /** Привязывает PIN-код к устройству. На одно устройство допускается только один PIN. */
    suspend fun createPin(userId: String, request: PinSetRequest) = withContext(Dispatchers.IO) {
        validatePin(request.pin)
        if (request.deviceName.length > 255) {
            throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Device name must not exceed 255 characters")
        }
        val deviceId = parseUuid(request.deviceId)
        transaction {
            val existing = DevicePinsTable.selectAll().where {
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq deviceId)
            }.singleOrNull()
            if (existing != null) {
                throw ApiException(HttpStatusCode.Conflict, "PIN_ALREADY_SET", "PIN already set")
            }
            try {
                DevicePinsTable.insert {
                    it[DevicePinsTable.id] = uuidFrom(uuid())
                    it[DevicePinsTable.userId] = uuidFrom(userId)
                    it[DevicePinsTable.deviceId] = deviceId
                    it[DevicePinsTable.deviceName] = request.deviceName
                    it[DevicePinsTable.pinHash] = PinHashes.hash(request.pin)
                    it[DevicePinsTable.failedAttempts] = 0
                    it[DevicePinsTable.lockCount] = 0
                    it[DevicePinsTable.lockedUntil] = null
                    it[DevicePinsTable.createdAt] = nowInstant()
                    it[DevicePinsTable.lastUsedAt] = nowInstant()
                }
            } catch (insertError: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                val sqlState = (insertError.cause as? java.sql.SQLException)?.sqlState
                if (sqlState == "23505") {
                    throw ApiException(HttpStatusCode.Conflict, "PIN_ALREADY_SET", "PIN already set")
                }
                throw insertError
            }
        }
    }

    /**
     * Вход по PIN-коду устройства с защитой от перебора:
     * после PIN_MAX_ATTEMPTS неверных попыток PIN блокируется на PIN_LOCKOUT_SECONDS,
     * после PIN_MAX_LOCK_COUNT блокировок — удаляется полностью.
     * Строка блокируется через SELECT ... FOR UPDATE, чтобы счётчики
     * не искажались при параллельных попытках входа.
     */
    suspend fun loginByPin(request: PinLoginRequest): TokenResponse = withContext(Dispatchers.IO) {
        val deviceId = parseUuid(request.deviceId)
        var errorToThrow: ApiException? = null
        var succeededUserId: String? = null
        transaction {
            val row = DevicePinsTable.selectAll().where { DevicePinsTable.deviceId eq deviceId }.forUpdate().firstOrNull()
                ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "PIN is not set")
            val rec = row.toPinRecord()
            rec.lockedUntil?.let { lockedUntil ->
                if (lockedUntil.isAfter(Instant.now())) {
                    errorToThrow = ApiException(
                        HttpStatusCode(423, "Locked"),
                        "PIN_LOCKED",
                        "PIN is locked",
                        mapOf("lockedUntil" to lockedUntil.toString()),
                    )
                    return@transaction
                }
            }
            if (!PinHashes.verify(request.pin, rec.pinHash)) {
                val failedAttempts = rec.failedAttempts + 1
                val attemptsLeft = AppConstants.PIN_MAX_ATTEMPTS - failedAttempts
                if (failedAttempts >= AppConstants.PIN_MAX_ATTEMPTS) {
                    val lockCount = rec.lockCount + 1
                    if (lockCount >= AppConstants.PIN_MAX_LOCK_COUNT) {
                        DevicePinsTable.deleteWhere { DevicePinsTable.id eq uuidFrom(rec.id) }
                        errorToThrow = ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "PIN has been removed")
                    } else {
                        val lockedUntil = Instant.now().plusSeconds(AppConstants.PIN_LOCKOUT_SECONDS).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
                        DevicePinsTable.update({ DevicePinsTable.id eq uuidFrom(rec.id) }) {
                            it[DevicePinsTable.failedAttempts] = 0
                            it[DevicePinsTable.lockCount] = lockCount
                            it[DevicePinsTable.lockedUntil] = lockedUntil
                        }
                        errorToThrow = ApiException(
                            HttpStatusCode(423, "Locked"),
                            "PIN_LOCKED",
                            "PIN is locked",
                            mapOf("lockedUntil" to lockedUntil.toString()),
                        )
                    }
                } else {
                    DevicePinsTable.update({ DevicePinsTable.id eq uuidFrom(rec.id) }) {
                        it[DevicePinsTable.failedAttempts] = failedAttempts
                    }
                    errorToThrow = ApiException(
                        HttpStatusCode.Unauthorized,
                        "INVALID_PIN",
                        "Invalid PIN",
                        mapOf("attemptsLeft" to attemptsLeft.toString()),
                    )
                }
            } else {
                DevicePinsTable.update({ DevicePinsTable.id eq uuidFrom(rec.id) }) {
                    it[DevicePinsTable.failedAttempts] = 0
                    it[DevicePinsTable.lockCount] = 0
                    it[DevicePinsTable.lockedUntil] = null
                    it[DevicePinsTable.lastUsedAt] = nowInstant()
                }
                succeededUserId = rec.userId
            }
        }
        errorToThrow?.let { throw it }
        val userId = succeededUserId ?: error("unreachable")
        // Токены выпускаются вне транзакции: через token exchange Keycloak либо локально.
        keycloak?.tokenExchange(userId) ?: sessions.issue(userId).toResponse(userId)
    }

    /** Смена PIN-кода: требует текущий PIN, сбрасывает счётчики неудачных попыток и блокировок. */
    suspend fun changePin(userId: String, request: PinChangeRequest) = withContext(Dispatchers.IO) {
        validatePin(request.newPin)
        val deviceId = parseUuid(request.deviceId)
        transaction {
            val row = DevicePinsTable.selectAll().where {
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq deviceId)
            }.singleOrNull() ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "PIN is not set")
            if (!PinHashes.verify(request.currentPin, row[DevicePinsTable.pinHash])) {
                throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "Invalid PIN")
            }
            DevicePinsTable.update({
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq deviceId)
            }) {
                it[DevicePinsTable.pinHash] = PinHashes.hash(request.newPin)
                it[DevicePinsTable.failedAttempts] = 0
                it[DevicePinsTable.lockCount] = 0
                it[DevicePinsTable.lockedUntil] = null
            }
        }
    }

    /** Удаляет PIN устройства пользователя. */
    suspend fun deletePin(userId: String, deviceId: String) = withContext(Dispatchers.IO) {
        val devId = parseUuid(deviceId)
        transaction {
            val deleted = DevicePinsTable.deleteWhere {
                (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq devId)
            }
            if (deleted == 0) throw ApiException(HttpStatusCode.Unauthorized, "INVALID_PIN", "PIN is not set")
        }
    }

    /** Список устройств пользователя с настроенным PIN. */
    suspend fun getPinDevices(userId: String): List<DevicePinDto> = withContext(Dispatchers.IO) {
        transaction {
            DevicePinsTable.selectAll().where { DevicePinsTable.userId eq uuidFrom(userId) }.map { row ->
                DevicePinDto.from(row.toPinRecord())
            }
        }
    }

    private fun isAdminEmail(email: String): Boolean = AuthSupport.isAdminEmail(config, email)

    private fun anyAdminExistsInDb(): Boolean = AuthSupport.anyAdminExistsInDb(config)

    private fun requireUser(userId: String): UserRecord = AuthSupport.requireUser(userId)

    private fun requireConfiguredAuthBackend() {
        AuthSupport.requireConfiguredAuthBackend(keycloak, localAuthEnabled)
    }
}
