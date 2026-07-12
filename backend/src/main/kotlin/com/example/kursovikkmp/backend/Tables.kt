package com.example.kursovikkmp.backend

import org.jetbrains.exposed.sql.ReferenceOption
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.javatime.timestamp

// Exposed-таблицы, соответствующие ERD из README и Flyway-миграциям.
// Внешние ключи через reference() соответствуют Flyway-миграции V1 и выявляют
// нарушения целостности в H2-тестах. Круговые FK (orders↔payments) обрабатываются
// отдельно через ALTER TABLE в Flyway-миграциях, а в Exposed — как plain uuid.
// Временные метки — timestamptz (V7), Exposed timestamp с java-time.

/** Пользователи. Уникальный email; is_admin — роль администратора. */
internal object UsersTable : Table("users") {
    val id = uuid("id")
    val email = varchar("email", 255)
    val passwordHash = varchar("password_hash", 512).default("")
    val fullName = varchar("full_name", 255)
    val phone = varchar("phone", 32).default("")
    val avatarUrl = text("avatar_url").nullable()
    val defaultAddressId = uuid("default_address_id").nullable()
    val isAdmin = bool("is_admin").default(false)
    val createdAt = timestamp("created_at")
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("users_email_idx", email)
    }
}

/** Категории каталога с иерархией через parent_id (self-reference). */
internal object CategoriesTable : Table("categories") {
    val id = uuid("id")
    val name = varchar("name", 255)
    val parentId = reference("parent_id", id, onDelete = ReferenceOption.SET_NULL).nullable()
    val iconUrl = text("icon_url").default("")
    val sortOrder = integer("sort_order").default(0)
    override val primaryKey = PrimaryKey(id)
}

/** Товары: цена/скидочная цена, остаток, рейтинг и счётчик продаж за 30 дней. */
internal object ProductsTable : Table("products") {
    val id = uuid("id")
    val categoryId = reference("category_id", CategoriesTable.id, onDelete = ReferenceOption.RESTRICT)
    val name = varchar("name", 255)
    val description = text("description").default("")
    val price = decimal("price", 12, 2)
    val discountPrice = decimal("discount_price", 12, 2).nullable()
    val stock = integer("stock").default(0)
    val rating = double("rating").nullable()
    val isActive = bool("is_active").default(true)
    val soldLast30Days = integer("sold_last_30_days").default(0)
    val createdAt = timestamp("created_at")
    override val primaryKey = PrimaryKey(id)
}

/** Изображения товара с порядком сортировки; удаляются каскадно вместе с товаром. */
internal object ProductImagesTable : Table("product_images") {
    val id = integer("id").autoIncrement()
    val productId = reference("product_id", ProductsTable.id, onDelete = ReferenceOption.CASCADE)
    val url = text("url")
    val sortOrder = integer("sort_order").default(0)
    override val primaryKey = PrimaryKey(id)
}

/** Позиции корзины: одна строка на пару пользователь+товар; price_snapshot — цена на момент добавления. */
internal object CartItemsTable : Table("cart_items") {
    val id = integer("id").autoIncrement()
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val productId = reference("product_id", ProductsTable.id, onDelete = ReferenceOption.CASCADE)
    val quantity = integer("quantity").default(0)
    val priceSnapshot = decimal("price_snapshot", 12, 2).nullable()
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("cart_items_user_product_idx", userId, productId)
    }
}

/** Адреса доставки пользователя. */
internal object AddressesTable : Table("addresses") {
    val id = uuid("id")
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val city = varchar("city", 255)
    val street = varchar("street", 255)
    val house = varchar("house", 64)
    val apartment = varchar("apartment", 64).default("")
    val comment = text("comment").nullable()
    override val primaryKey = PrimaryKey(id)
}

/** Заказы: статус, сумма, снимок адреса доставки и ссылка на платёж (plain uuid из-за циклического FK). */
internal object OrdersTable : Table("orders") {
    val id = uuid("id")
    val number = integer("number")
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val status = varchar("status", 32).default("CREATED")
    val totalAmount = decimal("total_amount", 12, 2)
    val deliveryAddressId = reference("delivery_address_id", AddressesTable.id, onDelete = ReferenceOption.RESTRICT)
    val paymentId = uuid("payment_id").nullable()
    val deliveryAddressSnapshot = varchar("delivery_address_snapshot", 512).nullable()
    val createdAt = timestamp("created_at")
    val comment = text("comment").nullable()
    override val primaryKey = PrimaryKey(id)
}

/** Позиции заказа со снимками имени и цены товара — история не зависит от изменений каталога. */
internal object OrderItemsTable : Table("order_items") {
    val id = integer("id").autoIncrement()
    val orderId = reference("order_id", OrdersTable.id, onDelete = ReferenceOption.CASCADE)
    val productId = uuid("product_id")
    val productName = varchar("product_name", 255)
    val quantity = integer("quantity")
    val priceSnapshot = decimal("price_snapshot", 12, 2)
    override val primaryKey = PrimaryKey(id)
}

/** Платежи по заказам: способ, статус и id транзакции платёжного шлюза. */
internal object PaymentsTable : Table("payments") {
    val id = uuid("id")
    val orderId = reference("order_id", OrdersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val method = varchar("method", 32)
    val status = varchar("status", 32).default("PENDING")
    val amount = decimal("amount", 12, 2)
    val transactionId = varchar("transaction_id", 255).nullable()
    override val primaryKey = PrimaryKey(id)
}

/** Отзывы на товары: не более одного отзыва пользователя на товар (уникальный индекс). */
internal object ReviewsTable : Table("reviews") {
    val id = uuid("id")
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val productId = reference("product_id", ProductsTable.id, onDelete = ReferenceOption.CASCADE)
    val rating = integer("rating")
    val text = text("text")
    val createdAt = timestamp("created_at")
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("reviews_user_product_idx", userId, productId)
    }
}

/** PIN-коды устройств: хеш PIN, счётчики неудачных попыток и блокировок. Одно устройство — один PIN. */
internal object DevicePinsTable : Table("device_pins") {
    val id = uuid("id")
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val deviceId = uuid("device_id")
    val deviceName = varchar("device_name", 255).default("")
    val pinHash = text("pin_hash")
    val failedAttempts = integer("failed_attempts").default(0)
    val lockCount = integer("lock_count").default(0)
    val lockedUntil = timestamp("locked_until").nullable()
    val createdAt = timestamp("created_at")
    val lastUsedAt = timestamp("last_used_at")
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("device_pins_user_device_idx", userId, deviceId)
        uniqueIndex("device_pins_device_idx", deviceId)
    }
}

/** Обработанные вебхуки платёжного шлюза — защита от повторной обработки. */
internal object ProcessedWebhooksTable : Table("processed_webhooks") {
    val webhookId = varchar("webhook_id", 255)
    val processedAt = timestamp("processed_at")
    override val primaryKey = PrimaryKey(webhookId)
}

/** Сохранённые ответы идемпотентных запросов (ключ + пользователь + эндпоинт). */
internal object IdempotencyKeysTable : Table("idempotency_keys") {
    val key = varchar("key", 255)
    val userId = uuid("user_id")
    val endpoint = varchar("endpoint", 64)
    val responseStatus = integer("response_status")
    val responseBody = text("response_body")
    val createdAt = timestamp("created_at")
    override val primaryKey = PrimaryKey(key, userId, endpoint)
}
