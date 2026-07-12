# Техническая документация backend ShopKMP

Документация описывает серверную часть мобильного маркетплейса ShopKMP —
REST API на Kotlin/Ktor для каталога товаров, корзины, заказов, платежей,
отзывов и аутентификации.

## Разделы

| Раздел | Описание |
| --- | --- |
| [01. Архитектура](01-architecture.md) | Структура проекта, слои, компоненты, фоновые задачи, observability |
| [02. API Reference](02-api-reference.md) | Все REST-эндпоинты, модели запросов/ответов, коды ошибок |
| [03. База данных](03-database.md) | Схема БД, таблицы, связи, Flyway-миграции, индексы |
| [04. Безопасность](04-security.md) | Аутентификация, JWT, PIN, rate limiting, вебхуки, валидация |
| [05. Конфигурация](05-configuration.md) | Переменные окружения, режимы запуска, конфигурация |
| [06. Развёртывание](06-deployment.md) | Docker, инфраструктура, порты, healthcheck |
| [07. Тестирование](07-testing.md) | Тесты, Testcontainers, H2, запуск тестов |

## Краткая сводка

| Параметр | Значение |
| --- | --- |
| Язык | Kotlin 2.3, JVM 21 |
| Фреймворк | Ktor 3.5.0 + Netty |
| ORM | Exposed 0.61.0 |
| Миграции | Flyway 11.15.0 |
| Пул соединений | HikariCP 7.0.2 |
| БД | PostgreSQL 16 (H2 — fallback для тестов) |
| Авторизация | Keycloak 26 (JWT + JWKS), локальный HS256 для тестов |
| Поиск | OpenSearch 2 (PostgreSQL FTS — fallback) |
| Rate limiting | Redis 7 (in-memory — fallback) |
| Логирование | Logback + logstash-logback-encoder, JSON access-логи |
| Сбор логов | Fluent Bit → OpenSearch |
| Хеширование паролей | Argon2id (password4j) |
| Пакет | `com.example.kursovikkmp.backend` |
| Точка входа | `ApplicationKt` (`Application.kt`) |
| Версия | 1.0.0 |

## Расположение исходников

```
backend/
├── build.gradle.kts              — сборка модуля
├── src/
│   ├── main/
│   │   ├── kotlin/com/example/kursovikkmp/backend/
│   │   │   ├── Application.kt        — точка входа, модуль Ktor, плагины
│   │   │   ├── AppConfig.kt          — конфигурация из окружения
│   │   │   ├── AppConstants.kt       — константы (TTL, лимиты)
│   │   │   ├── Routes.kt             — все REST-маршруты
│   │   │   ├── Models.kt             — DTO, request/response, records
│   │   │   ├── Tables.kt             — Exposed-таблицы
│   │   │   ├── Mappings.kt           — маппинг ResultRow → DTO
│   │   │   ├── Auth.kt               — Keycloak, TokenService, Passwords, PinHashes
│   │   │   ├── AuthSupport.kt        — вспомогательные функции авторизации
│   │   │   ├── AuthRateLimiter.kt    — rate limiter (Redis/in-memory)
│   │   │   ├── UserService.kt        — пользователи, PIN, смена пароля
│   │   │   ├── CatalogService.kt     — категории, товары, OpenSearch sync
│   │   │   ├── CartService.kt        — корзина
│   │   │   ├── OrderService.kt       — заказы, отмена, статусы
│   │   │   ├── PaymentService.kt     — платежи, вебхуки, возвраты
│   │   │   ├── PaymentGatewayClient.kt — интерфейс платёжного шлюза (mock)
│   │   │   ├── AddressService.kt     — адреса доставки
│   │   │   ├── ReviewService.kt      — отзывы, рейтинг
│   │   │   ├── SearchService.kt      — поиск (OpenSearch + PostgreSQL FTS)
│   │   │   ├── OpenSearchClient.kt   — клиент OpenSearch
│   │   │   ├── DatabaseFactory.kt    — инициализация БД, Flyway, HikariCP
│   │   │   ├── AsyncFileLogs.kt      — AccessLog, AdminAuditLog
│   │   │   ├── MockImages.kt         — генерация demo-изображений
│   │   │   └── Validators.kt         — валидация email/телефона/пароля/PIN
│   │   └── resources/
│   │       ├── db/migration/         — Flyway-миграции V1–V17
│   │       ├── openapi.json          — спецификация OpenAPI
│   │       ├── swagger-ui.html       — Swagger UI
│   │       ├── logback.xml           — конфигурация логирования
│   │       └── psw4j.properties      — конфигурация password4j
│   └── test/kotlin/com/example/kursovikkmp/backend/
│       ├── ApplicationTest.kt        — интеграционные тесты API
│       ├── OrderServiceTest.kt       — тесты заказов
│       ├── PaymentServiceTest.kt     — тесты платежей
│       ├── CartServiceTest.kt        — тесты корзины
│       ├── PinLockoutTest.kt         — тесты блокировки PIN
│       ├── ValidatePinTest.kt        — тесты валидации PIN
│       ├── AuthRateLimiterTest.kt    — тесты rate limiter
│       ├── KeycloakAuthBackendSignatureTest.kt — тесты JWT-верификации
│       └── PostgresIntegrationTest.kt — тесты на реальном PostgreSQL
└── uploads/                          — директория загруженных файлов
```
