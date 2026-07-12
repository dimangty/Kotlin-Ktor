package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode

// Валидация пользовательского ввода. Все функции при нарушении правил
// бросают ApiException с кодом VALIDATION_ERROR (HTTP 400).

/** Проверяет корректность формата email. */
internal fun validateEmail(email: String) {
    val regex = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    if (!regex.matches(email.trim())) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Invalid email")
    }
}

/** Формат телефона E.164: «+» и 8–15 цифр без ведущего нуля. */
internal val e164Regex = Regex("^\\+[1-9]\\d{7,14}$")

/** Проверяет телефон в формате E.164. */
internal fun validatePhone(phone: String) {
    if (!e164Regex.matches(phone.trim())) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Phone must be in E.164 format")
    }
}

/** Словарь распространённых паролей, которые запрещено использовать. */
internal val trivialPasswords = setOf(
    "password", "12345678", "qwerty12", "admin123", "letmein1", "welcome1",
    "monkey12", "dragon12", "master12", "access12", "shadow12", "11111111",
    "sunshine", "princess", "football", "iloveyou", "trustno1", "123456789",
)

/** Правила пароля: 8–128 символов, обязательно буквы и цифры, не из словаря тривиальных. */
internal fun validatePassword(password: String) {
    if (password.length < 8) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password must contain at least 8 characters")
    }
    if (password.length > 128) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password must not exceed 128 characters")
    }
    if (!password.any { it.isLetter() } || !password.any { it.isDigit() }) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password must contain both letters and digits")
    }
    if (password.lowercase() in trivialPasswords) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Password is too common, please choose a stronger one")
    }
}

/** Тривиальные PIN-коды (простые последовательности), которые запрещены. */
internal val trivialPins = setOf(
    "1234", "2345", "3456", "4567", "5678", "6789",
    "4321", "5432", "6543", "7654", "8765", "9876",
    "0123", "3210", "123456", "654321", "012345", "543210",
)

/**
 * Правила PIN-кода: 4–6 цифр, не одна и та же цифра, не из словаря тривиальных,
 * не повторяющийся шаблон (1212, 1122, 123123) и не монотонная последовательность.
 */
internal fun validatePin(pin: String) {
    if (pin.length !in 4..6 || !pin.all { it.isDigit() }) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must contain 4-6 digits")
    }
    if (pin.toSet().size <= 1) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be all the same digit")
    }
    if (pin in trivialPins) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must contain 4-6 non-trivial digits")
    }
    if (isRepeatingTwoDigitPattern(pin)) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be a repeated two-digit pattern")
    }
    if (isRepeatingBlock(pin)) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be a repeated block pattern")
    }
    if (isPairedDigitPattern(pin)) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be composed of paired repeated digits")
    }
    if (isLowEntropySequence(pin)) {
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "PIN must not be a simple ascending or descending sequence")
    }
}

/** Проверяет, состоит ли PIN из повторяющегося двухцифрового шаблона (например, 1212). */
private fun isRepeatingTwoDigitPattern(pin: String): Boolean {
    if (pin.length % 2 != 0) return false
    return pin.chunked(2).distinct().size == 1
}

/** Проверяет, состоит ли PIN из повторяющихся пар одинаковых цифр (например, 1122). */
private fun isPairedDigitPattern(pin: String): Boolean {
    if (pin.length % 2 != 0) return false
    return pin.chunked(2).all { it.length == 2 && it[0] == it[1] }
}

/** Проверяет, состоит ли PIN из повторяющегося блока цифр (например, 123123). */
private fun isRepeatingBlock(pin: String): Boolean {
    for (blockSize in 2..(pin.length / 2)) {
        if (pin.length % blockSize != 0) continue
        val block = pin.take(blockSize)
        if (pin == block.repeat(pin.length / blockSize)) {
            return true
        }
    }
    return false
}

/** Проверяет, является ли PIN монотонной возрастающей или убывающей последовательностью. */
private fun isLowEntropySequence(pin: String): Boolean {
    return pin.isAscendingSequence() || pin.isDescendingSequence()
}

/** Проверяет, что строка является возрастающей последовательностью цифр (например, 1234). */
private fun String.isAscendingSequence(): Boolean {
    for (i in 1 until length) {
        val prev = this[i - 1].digitToInt()
        val curr = this[i].digitToInt()
        if (curr != (prev + 1) % 10) return false
    }
    return true
}

/** Проверяет, что строка является убывающей последовательностью цифр (например, 4321). */
private fun String.isDescendingSequence(): Boolean {
    for (i in 1 until length) {
        val prev = this[i - 1].digitToInt()
        val curr = this[i].digitToInt()
        if (curr != (prev + 9) % 10) return false
    }
    return true
}

/** Регулярное выражение для проверки относительного URL аватара: только путь /uploads/... без «..» и «\». */
internal val avatarUrlRegex = Regex("^/uploads/[A-Za-z0-9._/\\-]+$")

/** Проверяет обязательность и длины полей адреса доставки. */
internal fun validateAddress(request: UpsertAddressRequest) {
    val city = request.city.trim()
    val street = request.street.trim()
    val house = request.house.trim()
    val apartment = request.apartment.trim()
    if (city.isEmpty() || city.length > 255)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "City must be 1-255 characters")
    if (street.isEmpty() || street.length > 255)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Street must be 1-255 characters")
    if (house.isEmpty() || house.length > 64)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "House must be 1-64 characters")
    if (apartment.length > 64)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Apartment must not exceed 64 characters")
}

/**
 * Проверяет URL аватара: только относительный путь /uploads/... без «..» и «\»
 * (защита от path traversal); при заданном userId путь обязан лежать
 * в каталоге этого пользователя — нельзя ссылаться на чужие файлы.
 */
internal fun validateAvatarUrl(url: String, userId: String? = null) {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.length > 512)
        throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "avatarUrl is required and must not exceed 512 characters")
    if (!avatarUrlRegex.matches(trimmed) || trimmed.contains("..") || trimmed.contains("\\"))
        throw ApiException(HttpStatusCode.BadRequest, "INVALID_AVATAR_URL", "avatarUrl must be a relative /uploads/... path")
    if (userId != null && !trimmed.startsWith("/uploads/users/$userId/"))
        throw ApiException(HttpStatusCode.BadRequest, "INVALID_AVATAR_URL", "avatarUrl must be under /uploads/users/{yourUserId}/")
}
