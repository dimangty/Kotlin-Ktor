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
    val id = uuid("id") // уникальный идентификатор пользователя
    val email = varchar("email", 255) // email (уникальный)
    val passwordHash = varchar("password_hash", 512).default("") // хеш пароля (пуст в режиме Keycloak)
    val fullName = varchar("full_name", 255) // полное имя
    val phone = varchar("phone", 32).default("") // телефон в формате E.164
    val avatarUrl = text("avatar_url").nullable() // относительный путь к аватару
    val defaultAddressId = uuid("default_address_id").nullable() // адрес по умолчанию
    val isAdmin = bool("is_admin").default(false) // флаг администратора
    val createdAt = timestamp("created_at") // дата регистрации
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("users_email_idx", email)
    }
}

/** Категории каталога с иерархией через parent_id (self-reference). */
internal object CategoriesTable : Table("categories") {
    val id = uuid("id") // уникальный идентификатор категории
    val name = varchar("name", 255) // название категории
    val parentId = reference("parent_id", id, onDelete = ReferenceOption.SET_NULL).nullable() // ссылка на родительскую категорию (self-reference)
    val iconUrl = text("icon_url").default("") // URL иконки категории
    val sortOrder = integer("sort_order").default(0) // порядок сортировки
    override val primaryKey = PrimaryKey(id)
}

/** Товары: цена/скидочная цена, остаток, рейтинг и счётчик продаж за 30 дней. */
internal object ProductsTable : Table("products") {
    val id = uuid("id") // уникальный идентификатор товара
    val categoryId = reference("category_id", CategoriesTable.id, onDelete = ReferenceOption.RESTRICT) // категория товара
    val name = varchar("name", 255) // название товара
    val description = text("description").default("") // описание товара
    val price = decimal("price", 12, 2) // обычная цена
    val discountPrice = decimal("discount_price", 12, 2).nullable() // скидочная цена, null если нет скидки
    val stock = integer("stock").default(0) // текущий остаток на складе
    val rating = double("rating").nullable() // средний рейтинг по отзывам, null если нет отзывов
    val isActive = bool("is_active").default(true) // флаг активности товара
    val soldLast30Days = integer("sold_last_30_days").default(0) // количество продаж за последние 30 дней
    val createdAt = timestamp("created_at") // дата добавления товара
    override val primaryKey = PrimaryKey(id)
}

/** Изображения товара с порядком сортировки; удаляются каскадно вместе с товаром. */
internal object ProductImagesTable : Table("product_images") {
    val id = integer("id").autoIncrement() // автоинкрементный идентификатор изображения
    val productId = reference("product_id", ProductsTable.id, onDelete = ReferenceOption.CASCADE) // товар
    val url = text("url") // URL изображения
    val sortOrder = integer("sort_order").default(0) // порядок сортировки
    override val primaryKey = PrimaryKey(id)
}

/** Позиции корзины: одна строка на пару пользователь+товар; price_snapshot — цена на момент добавления. */
internal object CartItemsTable : Table("cart_items") {
    val id = integer("id").autoIncrement() // автоинкрементный идентификатор позиции
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE) // пользователь
    val productId = reference("product_id", ProductsTable.id, onDelete = ReferenceOption.CASCADE) // товар
    val quantity = integer("quantity").default(0) // количество товара
    val priceSnapshot = decimal("price_snapshot", 12, 2).nullable() // цена товара на момент добавления в корзину
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("cart_items_user_product_idx", userId, productId)
    }
}

/** Адреса доставки пользователя. */
internal object AddressesTable : Table("addresses") {
    val id = uuid("id") // уникальный идентификатор адреса
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE) // пользователь
    val city = varchar("city", 255) // город
    val street = varchar("street", 255) // улица
    val house = varchar("house", 64) // дом
    val apartment = varchar("apartment", 64).default("") // квартира
    val comment = text("comment").nullable() // комментарий
    override val primaryKey = PrimaryKey(id)
}

/** Заказы: статус, сумма, снимок адреса доставки и ссылка на платёж (plain uuid из-за циклического FK). */
internal object OrdersTable : Table("orders") {
    val id = uuid("id") // уникальный идентификатор заказа
    val number = integer("number") // порядковый номер заказа
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE) // пользователь
    val status = varchar("status", 32).default("CREATED") // статус заказа
    val totalAmount = decimal("total_amount", 12, 2) // итоговая сумма заказа
    val deliveryAddressId = reference("delivery_address_id", AddressesTable.id, onDelete = ReferenceOption.RESTRICT) // адрес доставки
    val paymentId = uuid("payment_id").nullable() // ссылка на платёж (plain uuid, циклический FK)
    val deliveryAddressSnapshot = varchar("delivery_address_snapshot", 512).nullable() // снимок адреса доставки на момент заказа
    val createdAt = timestamp("created_at") // дата создания заказа
    val comment = text("comment").nullable() // комментарий к заказу
    override val primaryKey = PrimaryKey(id)
}

/** Позиции заказа со снимками имени и цены товара — история не зависит от изменений каталога. */
internal object OrderItemsTable : Table("order_items") {
    val id = integer("id").autoIncrement() // автоинкрементный идентификатор позиции
    val orderId = reference("order_id", OrdersTable.id, onDelete = ReferenceOption.CASCADE) // заказ
    val productId = uuid("product_id") // идентификатор товара (не FK, история не зависит от изменений каталога)
    val productName = varchar("product_name", 255) // название товара на момент заказа (снимок)
    val quantity = integer("quantity") // количество
    val priceSnapshot = decimal("price_snapshot", 12, 2) // цена товара на момент заказа (снимок)
    override val primaryKey = PrimaryKey(id)
}

/** Платежи по заказам: способ, статус и id транзакции платёжного шлюза. */
internal object PaymentsTable : Table("payments") {
    val id = uuid("id") // уникальный идентификатор платежа
    val orderId = reference("order_id", OrdersTable.id, onDelete = ReferenceOption.CASCADE) // заказ
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE) // пользователь
    val method = varchar("method", 32) // способ оплаты
    val status = varchar("status", 32).default("PENDING") // статус платежа
    val amount = decimal("amount", 12, 2) // сумма платежа
    val transactionId = varchar("transaction_id", 255).nullable() // идентификатор транзакции платёжного шлюза
    override val primaryKey = PrimaryKey(id)
}

/** Отзывы на товары: не более одного отзыва пользователя на товар (уникальный индекс). */
internal object ReviewsTable : Table("reviews") {
    val id = uuid("id") // уникальный идентификатор отзыва
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE) // пользователь, оставивший отзыв
    val productId = reference("product_id", ProductsTable.id, onDelete = ReferenceOption.CASCADE) // товар
    val rating = integer("rating") // оценка (1–5)
    val text = text("text") // текст отзыва
    val createdAt = timestamp("created_at") // дата создания отзыва
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("reviews_user_product_idx", userId, productId)
    }
}

/** PIN-коды устройств: хеш PIN, счётчики неудачных попыток и блокировок. Одно устройство — один PIN. */
internal object DevicePinsTable : Table("device_pins") {
    val id = uuid("id") // уникальный идентификатор записи PIN
    val userId = reference("user_id", UsersTable.id, onDelete = ReferenceOption.CASCADE) // пользователь
    val deviceId = uuid("device_id") // идентификатор устройства
    val deviceName = varchar("device_name", 255).default("") // название устройства
    val pinHash = text("pin_hash") // хеш PIN-кода
    val failedAttempts = integer("failed_attempts").default(0) // счётчик неудачных попыток ввода
    val lockCount = integer("lock_count").default(0) // счётчик блокировок
    val lockedUntil = timestamp("locked_until").nullable() // время окончания блокировки
    val createdAt = timestamp("created_at") // дата создания PIN-кода
    val lastUsedAt = timestamp("last_used_at") // дата последнего использования
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("device_pins_user_device_idx", userId, deviceId)
        uniqueIndex("device_pins_device_idx", deviceId)
    }
}

/** Обработанные вебхуки платёжного шлюза — защита от повторной обработки. */
internal object ProcessedWebhooksTable : Table("processed_webhooks") {
    val webhookId = varchar("webhook_id", 255) // идентификатор вебхука (защита от повторной обработки)
    val processedAt = timestamp("processed_at") // время обработки вебхука
    override val primaryKey = PrimaryKey(webhookId)
}

/** Сохранённые ответы идемпотентных запросов (ключ + пользователь + эндпоинт). */
internal object IdempotencyKeysTable : Table("idempotency_keys") {
    val key = varchar("key", 255) // ключ идемпотентности
    val userId = uuid("user_id") // пользователь
    val endpoint = varchar("endpoint", 64) // эндпоинт запроса
    val responseStatus = integer("response_status") // HTTP-статус сохранённого ответа
    val responseBody = text("response_body") // тело сохранённого ответа
    val createdAt = timestamp("created_at") // время создания записи
    override val primaryKey = PrimaryKey(key, userId, endpoint)
}
