package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import java.math.BigDecimal
import java.time.Instant
import kotlinx.serialization.Serializable

/**
 * Доменное исключение API: HTTP-статус, машинный код ошибки, сообщение
 * и необязательные детали. Преобразуется в JSON-ответ плагином StatusPages.
 */
internal class ApiException(
    val status: HttpStatusCode,
    val code: String,
    override val message: String,
    val details: Map<String, String>? = null,
) : RuntimeException(message)

/** Обёртка единого формата ошибок API: { "error": { ... } }. */
@Serializable
internal data class ApiErrorResponse(val error: ApiError)

/** Тело ошибки: машинный код, сообщение, traceId для поиска в логах, детали. */
@Serializable
internal data class ApiError(
    val code: String,
    val message: String,
    val traceId: String,
    val details: Map<String, String>? = null,
)

// ---------- Аутентификация и сессии ----------

/** Запрос регистрации нового пользователя. */
@Serializable
internal data class RegisterRequest(val email: String, val password: String, val fullName: String, val phone: String)

/** Запрос входа в систему по email и паролю. */
@Serializable
internal data class LoginRequest(val email: String, val password: String)

/** Запрос обновления токенов по refresh-токену. */
@Serializable
internal data class RefreshRequest(val refreshToken: String)

/** Запрос выхода из системы с инвалидацией refresh-токена. */
@Serializable
internal data class LogoutRequest(val refreshToken: String? = null)

/** Ответ на вход/регистрацию/refresh: пара токенов и срок жизни access-токена в секундах. */
@Serializable
internal data class TokenResponse(val userId: String, val accessToken: String, val refreshToken: String, val expiresIn: Int)

/** Запрос установки PIN-кода на устройство. */
@Serializable
internal data class PinSetRequest(val deviceId: String, val deviceName: String, val pin: String)

/** Запрос входа по PIN-коду устройства. */
@Serializable
internal data class PinLoginRequest(val deviceId: String, val pin: String)

/** Запрос смены PIN-кода устройства. */
@Serializable
internal data class PinChangeRequest(val deviceId: String, val currentPin: String, val newPin: String)

/** DTO PIN-кода устройства для API. */
@Serializable
internal data class DevicePinDto(
    val deviceId: String,
    val deviceName: String,
    val createdAt: String,
    val lastUsedAt: String,
    val lockedUntil: String?,
) {
    companion object {
        fun from(record: DevicePinRecord): DevicePinDto = DevicePinDto(
            record.deviceId,
            record.deviceName,
            record.createdAt.toString(),
            record.lastUsedAt.toString(),
            record.lockedUntil?.toString(),
        )
    }
}

/** DTO профиля пользователя. */
@Serializable
internal data class UserDto(
    val id: String,
    val email: String,
    val fullName: String,
    val phone: String,
    val avatarUrl: String?,
    val defaultAddressId: String?,
    val createdAt: String,
)

/** Ответ с данными текущей сессии пользователя. */
@Serializable
internal data class SessionResponse(
    val user: UserDto,
    val device: DeviceSessionDto,
    val cartItemsCount: Int,
)

/** DTO информации о PIN-коде устройства в рамках сессии. */
@Serializable
internal data class DeviceSessionDto(
    val pinEnabled: Boolean,
)

/** Запрос обновления профиля пользователя. */
@Serializable
internal data class UpdateProfileRequest(
    val fullName: String,
    val phone: String,
    val defaultAddressId: String? = null,
    val email: String? = null,
)

/** Запрос обновления URL аватара пользователя. */
@Serializable
internal data class AvatarRequest(val avatarUrl: String)

/** Запрос смены пароля пользователя. */
@Serializable
internal data class ChangePasswordRequest(val oldPassword: String, val newPassword: String)

// ---------- Каталог ----------

/** DTO категории каталога. */
@Serializable
internal data class CategoryDto(val id: String, val name: String, val parentId: String?, val iconUrl: String, val sortOrder: Int)

/** DTO товара с полной информацией для карточки товара. */
@Serializable
internal data class ProductDto(
    val id: String,
    val categoryId: String,
    val name: String,
    val description: String,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val price: BigDecimal,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val discountPrice: BigDecimal?,
    val stock: Int,
    val rating: Double?,
    val imageUrls: List<String>,
    val isActive: Boolean,
    val reviewsCount: Int = 0,
)

/** DTO краткой сводки товара для списков и каталога. */
@Serializable
internal data class ProductSummaryDto(
    val id: String,
    val categoryId: String,
    val name: String,
    val description: String,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val price: BigDecimal,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val discountPrice: BigDecimal?,
    val stock: Int,
    val rating: Double?,
    val imageUrls: List<String>,
    val reviewsCount: Int = 0,
)

/** Универсальная страница результатов для списочных эндпоинтов. */
@Serializable
internal data class PageResponse<T>(val items: List<T>, val page: Int, val size: Int, val totalPages: Int, val totalItems: Int)

/** Запрос изменения остатка товара (дельта). */
@Serializable
internal data class StockPatchRequest(val delta: Int)

// ---------- Корзина ----------

/** Запрос добавления товара в корзину. */
@Serializable
internal data class AddCartItemRequest(val productId: String, val quantity: Int)

/** Запрос изменения количества товара в корзине. */
@Serializable
internal data class UpdateCartItemRequest(val quantity: Int)

/** DTO корзины с позициями и общей суммой. */
@Serializable
internal data class CartDto(
    val id: String,
    val userId: String,
    val items: List<CartItemDto>,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val totalAmount: BigDecimal,
    val updatedAt: String,
)

/** Позиция корзины. priceSnapshot — цена на момент добавления товара в корзину. */
@Serializable
internal data class CartItemDto(
    val productId: String,
    val productName: String,
    val quantity: Int,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val priceSnapshot: BigDecimal,
    val imageUrl: String?,
    val isAvailable: Boolean = true,
)

// ---------- Заказы и платежи ----------

/** Жизненный цикл заказа: CREATED → PAID → ASSEMBLING → DELIVERING → COMPLETED (или CANCELLED). */
@Serializable
internal enum class OrderStatus { CREATED, PAID, ASSEMBLING, DELIVERING, COMPLETED, CANCELLED }

/** Способ оплаты: карта, СБП или при получении. */
@Serializable
internal enum class PaymentMethod { CARD, SBP, ON_DELIVERY }

/** Запрос создания заказа. */
@Serializable
internal data class CreateOrderRequest(val deliveryAddressId: String, val paymentMethod: PaymentMethod, val comment: String? = null)

/** DTO заказа с позициями, адресом доставки и способом оплаты. */
@Serializable
internal data class OrderDto(
    val id: String,
    val number: Int,
    val userId: String,
    val status: OrderStatus,
    val items: List<OrderItemDto>,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val totalAmount: BigDecimal,
    val deliveryAddressId: String,
    val deliveryAddress: String? = null,
    val paymentId: String?,
    val paymentMethod: PaymentMethod? = null,
    val createdAt: String,
    val comment: String?,
)

/** DTO позиции заказа с зафиксированной на момент покупки ценой. */
@Serializable
internal data class OrderItemDto(
    val productId: String,
    val productName: String,
    val quantity: Int,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val priceSnapshot: BigDecimal,
)

/** DTO адреса доставки. */
@Serializable
internal data class AddressDto(
    val id: String,
    val userId: String,
    val city: String,
    val street: String,
    val house: String,
    val apartment: String,
    val comment: String?,
)

/** Запрос создания или обновления адреса доставки. */
@Serializable
internal data class UpsertAddressRequest(
    val city: String,
    val street: String,
    val house: String,
    val apartment: String = "",
    val comment: String? = null,
)

/**
 * Жизненный цикл платежа: PENDING → AUTHORIZED → CAPTURED;
 * REFUND_PENDING/REFUNDED — возврат средств, FAILED/CANCELLED — неуспех или отмена.
 */
@Serializable
internal enum class PaymentStatus { PENDING, AUTHORIZED, CAPTURED, REFUND_PENDING, REFUNDED, FAILED, CANCELLED }

/** DTO платежа. */
@Serializable
internal data class PaymentDto(
    val id: String,
    val orderId: String,
    val method: PaymentMethod,
    val status: PaymentStatus,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val amount: BigDecimal,
    val transactionId: String?,
)

/** Ответ с результатом подтверждения платежа. */
@Serializable
internal data class PaymentConfirmResponse(val paymentId: String, val status: PaymentStatus, val paymentUrl: String?)

/** Статус результата вебхука платёжного шлюза. */
@Serializable
internal enum class PaymentWebhookStatus { CAPTURED, FAILED }

/** Тело вебхука платёжного шлюза о результате оплаты. */
@Serializable
internal data class PaymentWebhookRequest(val paymentId: String, val status: PaymentWebhookStatus, val transactionId: String? = null)

// ---------- Отзывы ----------

/** DTO отзыва о товаре. */
@Serializable
internal data class ReviewDto(
    val id: String,
    val userId: String,
    val authorName: String,
    val productId: String,
    val rating: Int,
    val text: String,
    val createdAt: String,
)

/** Запрос создания отзыва о товаре. */
@Serializable
internal data class CreateReviewRequest(val rating: Int, val text: String)

/** Запрос перехода заказа в новый статус. */
@Serializable
internal data class OrderStatusTransitionRequest(val status: OrderStatus)

/** Запрос создания нового товара в каталоге. */
@Serializable
internal data class CreateProductRequest(
    val categoryId: String,
    val name: String,
    val description: String,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val price: BigDecimal,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val discountPrice: BigDecimal? = null,
    val stock: Int = 0,
    val imageUrls: List<String> = emptyList(),
)

/** Запрос обновления существующего товара (все поля опциональны). */
@Serializable
internal data class UpdateProductRequest(
    val categoryId: String? = null,
    val name: String? = null,
    val description: String? = null,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val price: BigDecimal? = null,
    @Serializable(with = BigDecimalAsStringSerializer::class)
    val discountPrice: BigDecimal? = null,
    val stock: Int? = null,
    val isActive: Boolean? = null,
    val imageUrls: List<String>? = null,
)

// ---------- Внутренние записи (не сериализуются в API напрямую) ----------

/** Запись пользователя из БД; passwordHash пуст в режиме Keycloak. */
internal data class UserRecord(
    val id: String,
    val email: String,
    val passwordHash: String,
    val fullName: String,
    val phone: String,
    val avatarUrl: String?,
    val defaultAddressId: String?,
    val createdAt: Instant,
    val isAdmin: Boolean,
) {
    fun toDto() = UserDto(id, email, fullName, phone, avatarUrl, defaultAddressId, createdAt.toString())
}

internal data class ProductRecord(
    val id: String,
    val categoryId: String,
    val name: String,
    val description: String,
    val price: BigDecimal,
    val discountPrice: BigDecimal?,
    val stock: Int,
    val rating: Double?,
    val imageUrls: List<String>,
    val isActive: Boolean,
    val soldLast30Days: Int,
    val createdAt: Instant = Instant.EPOCH,
    val reviewsCount: Int = 0,
) {
    /** Фактическая цена продажи: скидочная, если задана, иначе базовая. */
    fun salePrice(): BigDecimal = discountPrice ?: price
    fun toDto() = ProductDto(id, categoryId, name, description, price, discountPrice, stock, rating, imageUrls, isActive, reviewsCount)
    fun toSummaryDto() = ProductSummaryDto(id, categoryId, name, description, price, discountPrice, stock, rating, imageUrls, reviewsCount)
}

internal data class DevicePinRecord(
    val id: String,
    val userId: String,
    val deviceId: String,
    val deviceName: String,
    val pinHash: String,
    val failedAttempts: Int,
    val lockCount: Int,
    val lockedUntil: Instant?,
    val createdAt: Instant,
    val lastUsedAt: Instant,
)

internal data class AddressRecord(
    val id: String,
    val userId: String,
    val city: String,
    val street: String,
    val house: String,
    val apartment: String,
    val comment: String?,
) {
    fun toDto() = AddressDto(id, userId, city, street, house, apartment, comment)
}

internal data class OrderRecord(
    val id: String,
    val number: Int,
    val userId: String,
    val status: OrderStatus,
    val items: List<OrderItemDto>,
    val totalAmount: BigDecimal,
    val deliveryAddressId: String,
    val deliveryAddress: String?,
    val paymentId: String?,
    val createdAt: Instant,
    val comment: String?,
) {
    fun toDto() = OrderDto(id, number, userId, status, items, totalAmount, deliveryAddressId, deliveryAddress, paymentId, null, createdAt.toString(), comment)
}

internal data class PaymentRecord(
    val id: String,
    val orderId: String,
    val userId: String,
    val method: PaymentMethod,
    val status: PaymentStatus,
    val amount: BigDecimal,
    val transactionId: String?,
) {
    fun toDto() = PaymentDto(id, orderId, method, status, amount, transactionId)
}

internal data class ReviewRecord(
    val id: String,
    val userId: String,
    val productId: String,
    val rating: Int,
    val text: String,
    val createdAt: Instant,
) {
    fun toDto(authorName: String) = ReviewDto(id, userId, authorName, productId, rating, text, createdAt.toString())
}

/**
 * Сериализует BigDecimal в JSON-строку (а не число), чтобы избежать
 * потери точности денежных сумм на стороне клиентов.
 */
private object BigDecimalAsStringSerializer : kotlinx.serialization.KSerializer<BigDecimal> {
    override val descriptor = kotlinx.serialization.descriptors.PrimitiveSerialDescriptor(
        "BigDecimalAsString",
        kotlinx.serialization.descriptors.PrimitiveKind.STRING,
    )

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: BigDecimal) {
        encoder.encodeString(value.stripTrailingZeros().toPlainString())
    }

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): BigDecimal =
        decoder.decodeString().toBigDecimal()
}
