package com.example.kursovikkmp.backend

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.slf4j.LoggerFactory
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction

// Инициализация подключения к PostgreSQL через HikariCP, запуск Flyway-миграций
// и возврат Database для Exposed-транзакций.
internal object DatabaseFactory {
    private val logger = LoggerFactory.getLogger(DatabaseFactory::class.java)

    /**
     * Подключает базу данных по переменным окружения (DATABASE_URL или POSTGRES_*).
     * Если БД не настроена, в режимах local/test поднимается H2 in-memory
     * с прямым созданием схемы и тестовыми данными; в остальных режимах — ошибка запуска.
     */
    fun init(config: AppConfig = AppConfig.fromEnvironment()): Database {
        val jdbcUrl = System.getenv("DATABASE_URL")
            ?: System.getenv("JDBC_DATABASE_URL")
            ?: System.getenv("POSTGRES_HOST")?.let { host ->
                val port = System.getenv("POSTGRES_PORT") ?: "5432"
                val db = System.getenv("POSTGRES_DB") ?: "shopkmp"
                "jdbc:postgresql://$host:$port/$db"
            }

        if (jdbcUrl.isNullOrBlank()) {
            val isTest = config.isTest
            val isLocal = config.appEnv == "local"
            if (!isTest && !isLocal) {
                throw IllegalStateException(
                    "Database is not configured. Set POSTGRES_HOST/POSTGRES_PORT/POSTGRES_DB " +
                        "or DATABASE_URL/JDBC_DATABASE_URL. H2 fallback is only available in APP_ENV=local or tests."
                )
            }
            logger.warn("Database is not configured. Using H2 in-memory (PostgreSQL mode).")
            val h2Config = HikariConfig().apply {
                this.jdbcUrl = "jdbc:h2:mem:shopkmp;DB_CLOSE_DELAY=-1;MODE=PostgreSQL"
                this.driverClassName = "org.h2.Driver"
                this.username = "sa"
                this.password = ""
                this.maximumPoolSize = 5
                this.isAutoCommit = false
                this.poolName = "shopkmp-h2-pool"
            }
            val h2DataSource = HikariDataSource(h2Config)
            val db = Database.connect(h2DataSource)
            // Создаём таблицы напрямую (Flyway миграции используют PostgreSQL-специфичный синтаксис)
            createTablesH2()
            seedDataH2()
            return db
        }

        val user = System.getenv("POSTGRES_USER") ?: "shopkmp"
        val dbPassword = System.getenv("POSTGRES_PASSWORD")
            ?: throw IllegalStateException("POSTGRES_PASSWORD must be set")

        // Flyway миграции — создаём схему по ERD из README.
        // Fail-fast: если миграция упала, приложение не стартует.
        try {
            Flyway.configure()
                .dataSource(jdbcUrl, user, dbPassword)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .load()
                .migrate()
        } catch (error: Exception) {
            logger.error("Flyway migration failed, aborting startup: ${error.message}", error)
            throw error
        }

        // HikariCP — пул соединений
        val config = HikariConfig().apply {
            this.jdbcUrl = jdbcUrl
            this.username = user
            this.password = dbPassword
            driverClassName = "org.postgresql.Driver"
            maximumPoolSize = 10
            minimumIdle = 2
            isAutoCommit = false
            transactionIsolation = "TRANSACTION_READ_COMMITTED"
            poolName = "shopkmp-pool"
            validate()
        }
        val dataSource = HikariDataSource(config)
        return Database.connect(dataSource)
    }

    // Создание таблиц в H2 (fallback режим без PostgreSQL)
    private fun createTablesH2() = transaction {
        SchemaUtils.create(
            UsersTable, CategoriesTable, ProductsTable, ProductImagesTable,
            CartItemsTable, AddressesTable, OrdersTable, OrderItemsTable,
            PaymentsTable, ReviewsTable, DevicePinsTable, ProcessedWebhooksTable,
            IdempotencyKeysTable,
        )
        exec("CREATE SEQUENCE IF NOT EXISTS order_number_seq START WITH 1042")
    }

    // Начальные данные каталога для H2 in-memory
    private fun seedDataH2() = transaction {
        // Очищаем таблицы (на случай повторного запуска)
        ProductImagesTable.deleteAll()
        ProductsTable.deleteAll()
        CategoriesTable.deleteAll()

        // Категории
        val electronicsId = java.util.UUID.fromString("11111111-1111-1111-1111-111111111111")
        val homeId = java.util.UUID.fromString("22222222-2222-2222-2222-222222222222")
        val sportId = java.util.UUID.fromString("33333333-3333-3333-3333-333333333333")
        val kidsId = java.util.UUID.fromString("44444444-4444-4444-4444-444444444444")
        val audioId = java.util.UUID.fromString("55555555-5555-5555-5555-555555555555")

        listOf(
            Triple(electronicsId, "Электроника", null as java.util.UUID?),
            Triple(homeId, "Дом", null),
            Triple(sportId, "Спорт", null),
            Triple(kidsId, "Дети", null),
            Triple(audioId, "Наушники", electronicsId),
        ).forEachIndexed { index, (id, name, parentId) ->
            CategoriesTable.insert {
                it[CategoriesTable.id] = id
                it[CategoriesTable.name] = name
                it[CategoriesTable.parentId] = parentId
                it[CategoriesTable.iconUrl] = "/icons/${name.lowercase()}.svg"
                it[CategoriesTable.sortOrder] = (index + 1) * 10
            }
        }

        // Товары
        data class ProductSeed(
            val id: java.util.UUID,
            val categoryId: java.util.UUID,
            val name: String,
            val description: String,
            val price: java.math.BigDecimal,
            val discountPrice: java.math.BigDecimal?,
            val stock: Int,
            val rating: Double,
            val soldLast30Days: Int,
            val imageFile: String,
        )

        val products = listOf(
            ProductSeed(java.util.UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1"), audioId, "Беспроводные наушники", "Шумоподавление, Bluetooth 5.3, USB-C и до 32 часов работы.", java.math.BigDecimal("4990"), null, 18, 4.7, 340, "headphones.jpg"),
            ProductSeed(java.util.UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa2"), homeId, "Кухонный блендер", "Стеклянная чаша, 6 скоростей и режим колки льда.", java.math.BigDecimal("6490"), null, 9, 4.6, 280, "blender.jpg"),
            ProductSeed(java.util.UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa3"), sportId, "Фитнес-браслет", "Пульс, сон, тренировки и защита от воды.", java.math.BigDecimal("3990"), java.math.BigDecimal("3490"), 24, 4.5, 180, "watch.jpg"),
            ProductSeed(java.util.UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa4"), kidsId, "Детский рюкзак", "Легкий рюкзак с эргономичной спинкой.", java.math.BigDecimal("2490"), null, 31, 4.8, 155, "backpack.jpg"),
            ProductSeed(java.util.UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa5"), homeId, "Настольная лампа", "Теплый и холодный свет, диммер и компактное основание.", java.math.BigDecimal("1990"), null, 45, 4.4, 121, "lamp.jpg"),
        )

        products.forEach { p ->
            ProductsTable.insert {
                it[ProductsTable.id] = p.id
                it[ProductsTable.categoryId] = p.categoryId
                it[ProductsTable.name] = p.name
                it[ProductsTable.description] = p.description
                it[ProductsTable.price] = p.price
                it[ProductsTable.discountPrice] = p.discountPrice
                it[ProductsTable.stock] = p.stock
                it[ProductsTable.rating] = p.rating
                it[ProductsTable.isActive] = true
                it[ProductsTable.soldLast30Days] = p.soldLast30Days
                it[ProductsTable.createdAt] = nowInstant()
            }
            ProductImagesTable.insert {
                it[ProductImagesTable.productId] = p.id
                it[ProductImagesTable.url] = p.imageFile
                it[ProductImagesTable.sortOrder] = 0
            }
        }
    }
}
