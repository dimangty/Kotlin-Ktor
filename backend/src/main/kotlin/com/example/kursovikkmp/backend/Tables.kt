package com.example.kursovikkmp.backend

import org.jetbrains.exposed.sql.Table

// Exposed-таблицы, соответствующие ERD из README и Flyway-миграциям.
// Временные метки хранятся как ISO-строки (varchar) для совместимости с существующим API.

internal object UsersTable : Table("users") {
    val id = uuid("id")
    val email = varchar("email", 255)
    val passwordHash = varchar("password_hash", 512).default("")
    val fullName = varchar("full_name", 255)
    val phone = varchar("phone", 32).default("")
    val avatarUrl = text("avatar_url").nullable()
    val defaultAddressId = uuid("default_address_id").nullable()
    val isAdmin = bool("is_admin").default(false)
    val createdAt = varchar("created_at", 64).default("")
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("users_email_idx", email)
    }
}

internal object CategoriesTable : Table("categories") {
    val id = uuid("id")
    val name = varchar("name", 255)
    val parentId = uuid("parent_id").nullable()
    val iconUrl = text("icon_url").default("")
    val sortOrder = integer("sort_order").default(0)
    override val primaryKey = PrimaryKey(id)
}

internal object ProductsTable : Table("products") {
    val id = uuid("id")
    val categoryId = uuid("category_id")
    val name = varchar("name", 255)
    val description = text("description").default("")
    val price = decimal("price", 12, 2)
    val discountPrice = decimal("discount_price", 12, 2).nullable()
    val stock = integer("stock").default(0)
    val rating = double("rating").default(0.0)
    val isActive = bool("is_active").default(true)
    val soldLast30Days = integer("sold_last_30_days").default(0)
    val createdAt = varchar("created_at", 64).default("")
    override val primaryKey = PrimaryKey(id)
}

internal object ProductImagesTable : Table("product_images") {
    val id = integer("id").autoIncrement()
    val productId = uuid("product_id")
    val url = text("url")
    val sortOrder = integer("sort_order").default(0)
    override val primaryKey = PrimaryKey(id)
}

internal object CartItemsTable : Table("cart_items") {
    val id = integer("id").autoIncrement()
    val userId = uuid("user_id")
    val productId = uuid("product_id")
    val quantity = integer("quantity").default(0)
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("cart_items_user_product_idx", userId, productId)
    }
}

internal object AddressesTable : Table("addresses") {
    val id = uuid("id")
    val userId = uuid("user_id")
    val city = varchar("city", 255)
    val street = varchar("street", 255)
    val house = varchar("house", 64)
    val apartment = varchar("apartment", 64).default("")
    val comment = text("comment").nullable()
    override val primaryKey = PrimaryKey(id)
}

internal object OrdersTable : Table("orders") {
    val id = uuid("id")
    val number = integer("number")
    val userId = uuid("user_id")
    val status = varchar("status", 32).default("CREATED")
    val totalAmount = decimal("total_amount", 12, 2)
    val deliveryAddressId = uuid("delivery_address_id")
    val paymentId = uuid("payment_id").nullable()
    val createdAt = varchar("created_at", 64).default("")
    val comment = text("comment").nullable()
    override val primaryKey = PrimaryKey(id)
}

internal object OrderItemsTable : Table("order_items") {
    val id = integer("id").autoIncrement()
    val orderId = uuid("order_id")
    val productId = uuid("product_id")
    val productName = varchar("product_name", 255)
    val quantity = integer("quantity")
    val priceSnapshot = decimal("price_snapshot", 12, 2)
    override val primaryKey = PrimaryKey(id)
}

internal object PaymentsTable : Table("payments") {
    val id = uuid("id")
    val orderId = uuid("order_id")
    val userId = uuid("user_id")
    val method = varchar("method", 32)
    val status = varchar("status", 32).default("PENDING")
    val amount = decimal("amount", 12, 2)
    val transactionId = varchar("transaction_id", 255).nullable()
    override val primaryKey = PrimaryKey(id)
}

internal object ReviewsTable : Table("reviews") {
    val id = uuid("id")
    val userId = uuid("user_id")
    val productId = uuid("product_id")
    val rating = integer("rating")
    val text = text("text")
    val createdAt = varchar("created_at", 64).default("")
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("reviews_user_product_idx", userId, productId)
    }
}

internal object DevicePinsTable : Table("device_pins") {
    val id = uuid("id")
    val userId = uuid("user_id")
    val deviceId = uuid("device_id")
    val deviceName = varchar("device_name", 255).default("")
    val pinHash = text("pin_hash")
    val failedAttempts = integer("failed_attempts").default(0)
    val lockCount = integer("lock_count").default(0)
    val lockedUntil = varchar("locked_until", 64).nullable()
    val createdAt = varchar("created_at", 64).default("")
    val lastUsedAt = varchar("last_used_at", 64).default("")
    override val primaryKey = PrimaryKey(id)
    init {
        uniqueIndex("device_pins_user_device_idx", userId, deviceId)
        uniqueIndex("device_pins_device_idx", deviceId)
    }
}
