# Архитектура backend

## Обзор

Backend ShopKMP — монолитное Kotlin/Ktor-приложение, предоставляющее REST API
для мобильного клиента. Исходный код расположен в одном пакете
`com.example.kursovikkmp.backend` (23 файла), без модульного разбиения по доменам.
Внедрение зависимостей — ручное (без DI-фреймворка): сервисы создаются в
`Application.module()` и передаются в функции-расширения `Route`.

## Слои приложения

```
┌─────────────────────────────────────────────────────────┐
│  HTTP-слой (Ktor + Netty)                               │
│  Application.kt — плагины, middleware, routing          │
│  Routes.kt — REST-эндпоинты                             │
├─────────────────────────────────────────────────────────┤
│  Сервисный слой (бизнес-логика)                         │
│  UserService, CatalogService, OrderService,             │
│  CartService, PaymentService, AddressService,           │
│  ReviewService, SearchService                           │
├─────────────────────────────────────────────────────────┤
│  Слой данных (Exposed ORM)                              │
│  Tables.kt — определение таблиц                         │
│  Mappings.kt — маппинг ResultRow → Record/DTO           │
│  DatabaseFactory.kt — HikariCP, Flyway                  │
├─────────────────────────────────────────────────────────┤
│  Инфраструктура                                         │
│  PostgreSQL, Keycloak, OpenSearch, Redis                │
└─────────────────────────────────────────────────────────┘
```

## Инициализация приложения

Точка входа — `main()` в `Application.kt:57`. Запускает `embeddedServer(Netty)`
на порту из `PORT` (по умолчанию 8080), хост `0.0.0.0`.

`Application.module()` (`Application.kt:77`) выполняет:

1. **Конфигурация JSON** — `Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }`
2. **Чтение конфигурации** — `AppConfig.fromEnvironment()`
3. **Инициализация БД** — `DatabaseFactory.init()` (Flyway + HikariCP)
4. **Создание сервисов** — Keycloak, TokenService, UserService, CatalogService,
   OrderService, PaymentService, CartService, AddressService, ReviewService,
   SearchService, AccessLog, AdminAuditLog
5. **Запуск фоновых задач** — OpenSearch индексация, очистка истёкших заказов,
   вебхуков, идемпотентных ключей
6. **Установка Ktor-плагинов** — CallLogging, ContentNegotiation, CORS,
   Authentication (JWT), StatusPages, rate limiter interceptor
7. **Регистрация маршрутов** — health, images, uploads, swagger, `/api/v1/*`

## Плагины Ktor

| Плагин | Назначение |
| --- | --- |
| `CallLogging` | Логирование каждого запроса через SLF4J |
| `ContentNegotiation` | JSON-сериализация через kotlinx.serialization |
| `CORS` | Управление CORS-политикой (см. [05-configuration](05-configuration.md)) |
| `Authentication` | JWT-верификация через JWKS Keycloak (имя провайдера: `keycloak-jwt`) |
| `StatusPages` | Единая обработка ошибок: `ApiException`, `BadRequestException`, `Throwable` |

## Middleware (interceptors)

### Monitoring-перехватчик (`Application.kt:227`)

Выполняется для каждого запроса:

1. Генерирует `traceId` (UUID) и сохраняет в `call.attributes` и MDC
2. Замеряет длительность запроса
3. В `finally` пишет запись в `AccessLog` (JSON-строка в файл):
   `time`, `method`, `uri`, `status`, `durationMs`, `userAgent`, `traceId`

### Rate limiter-перехватчик (`Application.kt:200`)

Включается, если `appConfig.rateLimitEnabled == true`. Применяется к эндпоинтам:
`/auth/register`, `/auth/login`, `/auth/refresh`, `/auth/pin/*`,
`/users/me/change-password`. При превышении лимита бросает `ApiException(429, RATE_LIMIT_EXCEEDED)`.

## Сервисы

### UserService

Управляет пользователями, аутентификацией и PIN-кодами.

- **Регистрация** — валидация email/телефона/пароля, создание пользователя в
  Keycloak (или локально), запись в БД. Первый admin-email регистрант получает
  флаг `is_admin`, если в БД ещё нет админов (защита от race condition через
  partial unique index V14).
- **Логин** — делегируется Keycloak (password grant) или локальная проверка
  пароля (Argon2id).
- **PIN** — установка, вход (token exchange в Keycloak), смена, удаление,
  список устройств. PIN хешируется Argon2id. Блокировка после 5 неудачных
  попыток (3 цикла блокировки → удаление PIN).
- **Профиль** — обновление `fullName`, `phone`, `defaultAddressId`. Email
  нельзя менять через этот эндпоинт.
- **Аватар** — обновление URL (валидация пути `/uploads/users/{userId}/...`).
- **Смена пароля** — через Keycloak admin API или локально.

### CatalogService

Управление каталогом: категории, товары, изображения.

- **Категории** — древовидная структура (`parent_id`), кэш дерева потомков
  (TTL 300 сек, `@Volatile` + `synchronized`).
- **Товары** — список с пагинацией, сортировкой (`price_asc`, `price_desc`,
  `rating`, `new`, по умолчанию по имени), фильтр по категории (включая
  потомков). Детальный просмотр только активных товаров.
- **Admin-операции** — создание, обновление, удаление товаров, корректировка
  остатков (`PATCH /products/{id}/stock`). После CUD-операций синхронизирует
  индекс OpenSearch.
- **Bulk-индексация** — при старте, если индекс OpenSearch пуст, все активные
  товары индексируются пакетом.

### CartService

Корзина пользователя. Хранится в таблице `cart_items` (одна активная корзина
на пользователя, без отдельной сущности "корзина").

- **Добавление** — проверка активности товара и остатка, суммирование
  количества при повторном добавлении. Поддержка идемпотентности через
  заголовок `Idempotency-Key`.
- **Обновление** — изменение количества; `quantity <= 0` удаляет позицию.
- **Цена** — `priceSnapshot` обновляется на текущую цену товара при каждом
  добавлении/обновлении (не замораживается до оформления заказа).

### OrderService

Заказы и их жизненный цикл.

- **Создание** — в одной транзакции: блокировка корзины (`forUpdate`),
  проверка остатков, списание stock, генерация номера через `NEXTVAL('order_number_seq')`,
  создание заказа + позиций + платежа, очистка корзины. Поддержка
  идемпотентности через `Idempotency-Key` (SAVEPOINT + retry при 23505).
- **Отмена** — возврат остатков на склад, отмена платежа (void/refund через
  платёжный шлюз). Доступно только для статусов `CREATED` и `PAID`.
- **Переход статуса** — admin-only, строгий конечный автомат:
  `PAID → ASSEMBLING → DELIVERING → COMPLETED`.
- **Очистка истёкших заказов** — фоновая задача: `CREATED` + `PENDING` платеж
  старше 15 мин → `CANCELLED`; `CREATED` + `AUTHORIZED` платеж старше 120 мин →
  `CANCELLED` + void.

### PaymentService

Платежи и вебхуки.

- **Подтверждение** — `CARD`/`SBP` → `AUTHORIZED` (возврат URL для оплаты),
  `ON_DELIVERY` → `CAPTURED` (заказ сразу `PAID`).
- **Вебхук** — атомарная обработка: вставка в `processed_webhooks` (защита
  от дублей), проверка статуса `AUTHORIZED`, переход в `CAPTURED` или `FAILED`.
  При `CAPTURED` заказ переходит в `PAID`.
- **Возврат** — admin-only, вызов `refund` шлюза, переход в `REFUND_PENDING`
  или `REFUNDED`. При возврате заказ отменяется, остатки возвращаются.

### AddressService

Адреса доставки. CRUD с проверкой принадлежности пользователю. Запрет удаления
адреса, используемого в активном заказе. Первый созданный адрес автоматически
становится `defaultAddressId`.

### ReviewService

Отзывы на товары.

- **Создание** — проверка: товар активен, отзыв ещё не оставлен, есть
  завершённый заказ с этим товаром (`COMPLETED`). После создания — пересчёт
  среднего рейтинга товара.
- **Удаление** — автор отзыва или admin. После удаления — пересчёт рейтинга.
- **Рейтинг** — `products.rating` обновляется как `AVG(reviews.rating)`;
  `null`, если отзывов нет.

### SearchService

Поиск товаров. Двухуровневая стратегия:

1. **OpenSearch** (основной) — `multi_match` по полям `name^3`, `description`.
   Возвращает ID товаров, которые фильтруются в PostgreSQL по категории, цене.
2. **PostgreSQL FTS** (fallback) — если OpenSearch недоступен или вернул
   пустой результат: `websearch_to_tsquery('russian', ?)` + `ts_rank` для
   релевантной сортировки. Если FTS недоступен — `LIKE` по имени/описанию.

`popularProducts` — SQL-запрос с агрегацией продаж из `order_items` за последние
30 дней (статусы `COMPLETED`, `PAID`) + fallback на `sold_last_30_days`.

## Фоновые задачи

Запускаются в `CoroutineScope(SupervisorJob() + Dispatchers.IO)` при старте
приложения. Отменяются при `ApplicationStopping`.

| Задача | Интервал | Назначение |
| --- | --- | --- |
| OpenSearch init | Однократно при старте | `ensureIndex()`, bulk-индексация если индекс пуст |
| `cancelExpiredOrders` | 60 сек | Отмена `CREATED` заказов с `PENDING` (15 мин) и `AUTHORIZED` (120 мин) платежами |
| `cleanupExpiredWebhooks` | 5 мин | Удаление записей из `processed_webhooks` старше 360 сек |
| `cleanupExpiredIdempotencyKeys` | 1 час | Удаление идемпотентных ключей старше 24 часов |

## Observability

### Логирование

| Компонент | Формат | Назначение |
| --- | --- | --- |
| Logback (console) | Текст | Стандартные логи приложения |
| Logback (file) | JSON (logstash) | `/var/log/shopkmp/shopkmp.app.log` с `traceId` в MDC |
| `AccessLog` | JSON lines | Access-логи в файл (`ACCESS_LOG_PATH`), асинхронная запись |
| `AdminAuditLog` | JSON lines | Журнал admin-действий в файл (`ADMIN_AUDIT_LOG_PATH`) |

`AccessLog` и `AdminAuditLog` используют асинхронную запись через
`LinkedBlockingQueue` (ёмкость 10 000) и daemon-поток writer. Логи пишутся
батчами (до 100 записей за flush).

### Fluent Bit → OpenSearch

Access-логи из файла `/var/log/shopkmp/shopkmp.access.log` читаются Fluent Bit
и отправляются в OpenSearch (индекс `shopkmp-logs-*`). OpenSearch Dashboards
используются для визуализации.

### Health-эндпоинты

| Эндпоинт | Назначение |
| --- | --- |
| `GET /health` | Liveness — всегда `{"status":"UP"}` |
| `GET /health/ready` | Readiness — пинг БД (`SELECT 1`), `503` если БД недоступна |

### traceId

Каждый запрос получает уникальный `traceId` (UUID), который:
- Сохраняется в `call.attributes[TraceIdKey]`
- Помещается в MDC (`traceId`) для логов
- Включается в ответ об ошибке (`ApiError.traceId`)

## Обработка ошибок

`StatusPages` (`Application.kt:214`) перехватывает:

| Исключение | HTTP-статус | Код | Поведение |
| --- | --- | --- | --- |
| `ApiException` | Из исключения | Из исключения | Возвращает `ApiErrorResponse` с `code`, `message`, `traceId`, `details` |
| `BadRequestException` | 400 | `BAD_REQUEST` | Некорректный JSON или параметры |
| `Throwable` | 500 | `INTERNAL_ERROR` | Логирует полный stacktrace с traceId |

Формат ошибки:

```json
{
  "error": {
    "code": "PRODUCT_NOT_FOUND",
    "message": "Product not found",
    "traceId": "b8f3c1d2-...",
    "details": null
  }
}
```

## Статические ресурсы

| Эндпоинт | Ресурс |
| --- | --- |
| `GET /swagger` | `swagger-ui.html` из resources |
| `GET /openapi.json` | `openapi.json` из resources |
| `GET /swagger-ui/swagger-ui.css` | CSS Swagger UI |
| `GET /swagger-ui/swagger-ui-bundle.js` | JS Swagger UI |
| `GET /images/products/{name}` | Demo-изображения товаров (генерируются `MockImages`) |
| `GET /uploads/{path...}` | Публичные загруженные файлы (кроме `/users/`) |
| `GET /uploads/users/{path...}` | Аватары пользователей (требует JWT, проверка владельца) |
