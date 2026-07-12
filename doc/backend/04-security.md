# Безопасность

## Режимы аутентификации

Backend поддерживает два режима, определяемые переменной окружения:

| Режим | Условие | Токен | Верификация |
| --- | --- | --- | --- |
| **Keycloak** | `KEYCLOAK_URL` задан (по умолчанию) | JWT RS256 от Keycloak | JWKS endpoint, проверка issuer + audience |
| **Локальный** | `AUTH_BACKEND=local` | JWT HS256 от `TokenService` | HMAC-SHA256 с `LOCAL_JWT_SECRET` |

В Keycloak-режиме защищённые эндпоинты обёрнуты в `authenticate("keycloak-jwt")`,
который проверяет подпись через `JwkProviderBuilder` (кэш 10 ключей на 24 часа,
rate limit 10 запросов в минуту). Дополнительно проверяется audience: токен
действителен, если `keycloak.clientId` есть в `aud` или равен `azp`.

В локальном режиме `TokenService` выпускает HS256-токены с `LOCAL_JWT_SECRET`.
Если секрет не задан и `APP_ENV` не `local`/`test` — приложение падает при
старте (fail-fast).

## TTL токенов

| Токен | TTL | Источник |
| --- | --- | --- |
| Access token | 300 сек (5 мин) | `AppConstants.ACCESS_TOKEN_TTL_SECONDS` |
| Refresh token | 2 592 000 сек (30 дней) | `AppConstants.REFRESH_TOKEN_TTL_SECONDS` |

В локальном режиме `TokenService` хранит refresh-токены и отозванные JTI
в `ConcurrentHashMap`. Очистка истёкших записей — по таймеру.

## Хеширование

### Пароли

`Passwords` (`Auth.kt:589`) — библиотека **password4j** (1.8.4):

- **Хеширование:** `Password.hash(value).addRandomSalt().withArgon2()` → Argon2id
- **Проверка:** `Password.check(value, stored).withArgon2()`
- **Legacy PBKDF2:** поддерживается чтение старого формата `salt:hash`
  (PBKDF2WithHmacSHA256, 120 000 итераций, 256 бит)

### PIN-коды

`PinHashes` (`Auth.kt:615`) — также Argon2id через password4j.

## Валидация паролей

`validatePassword()` (`Validators.kt:26`):

- Длина: 8–128 символов
- Должен содержать буквы **и** цифры
- Чёрный список тривиальных паролей: `password`, `12345678`, `qwerty12`,
  `admin123`, `letmein1`, `welcome1`, и др. (18 штук)

## Валидация PIN

`validatePin()` (`Validators.kt:47`):

- 4–6 цифр
- Не все одинаковые (`1111`)
- Не тривиальные (`1234`, `2345`, `4321`, `123456`, `654321`, и др.)
- Не повторяющийся двухзначный паттерн (`1212`, `1010`)
- Не повторяющийся блок (`123123`)
- Не парные повторяющиеся цифры (`1122`, `3344`)
- Не простая восходящая/нисходящая последовательность (`1234`, `9876`)

## Блокировка PIN

`loginByPin()` (`UserService.kt:335`):

| Параметр | Значение | Константа |
| --- | --- | --- |
| Максимум попыток | 5 | `PIN_MAX_ATTEMPTS` |
| Время блокировки | 300 сек (5 мин) | `PIN_LOCKOUT_SECONDS` |
| Максимум блокировок | 3 | `PIN_MAX_LOCK_COUNT` |

Логика:
1. После 5 неудачных попыток → блокировка на 5 минут, `failedAttempts` сбрасывается
2. После 3 блокировок → PIN удаляется, пользователь должен войти по паролю
3. Успешный вход → сброс `failedAttempts`, `lockCount`, `lockedUntil`

Используется `SELECT ... FOR UPDATE` для защиты от race condition при
параллельных попытках.

## Token Exchange (Keycloak)

PIN-вход в Keycloak-режиме использует **token exchange**
(`urn:ietf:params:oauth:grant-type:token-exchange`):

- Отдельный low-privilege клиент `shopkmp-pin-exchange` (не основной
  `shopkmp-backend`)
- Параметр `audience` = `shopkmp-backend` (аудитория ограничена)
- **Admin-пользователи исключены** из token exchange — проверка ролей через
  Keycloak Admin API перед обменом (защита от эскалации привилегий)
- Роль `token-exchange` в Keycloak не входит в default roles

## Rate Limiting

`AuthRateLimiter` (`AuthRateLimiter.kt`) — ограничение запросов по IP.

| Эндпоинт | Лимит (запросов/мин) | Константа |
| --- | --- | --- |
| `/auth/register` | 3 | `REGISTER_LIMIT` |
| `/auth/login` | 5 | `LOGIN_LIMIT` |
| `/auth/refresh` | 10 | `REFRESH_LIMIT` |
| `/auth/pin/login` | 10 | `PIN_LOGIN_LIMIT` |
| `/auth/pin` (set/change/delete) | 10 | `PIN_LIMIT` |
| `/users/me/change-password` | 5 | `CHANGE_PASSWORD_LIMIT` |
| `/auth/pin/devices` (GET) | не ограничен | — |

**Реализация:**
- **Redis** (основная) — Lua-скрипт `INCR` + `EXPIRE`, атомарный счётчик.
  Включается при `REDIS_URL`. Работает across реплики.
- **In-memory** (fallback) — `ConcurrentHashMap<String, Window>`.
  Одноинстансовая. Daemon-поток очищает истёкшие бакеты каждую минуту.
- **X-Forwarded-For** — при `TRUSTED_PROXIES` берёт реальный IP из заголовка
  (последний не-trusted адрес в цепочке)

При превышении → `ApiException(429, RATE_LIMIT_EXCEEDED)`.

## Вебхуки платежей

`validateWebhookSignature()` (`Routes.kt:439`):

- **Секрет:** `PAYMENT_WEBHOOK_SECRET` (обязателен)
- **Алгоритм:** HMAC-SHA256
- **Подпись:** `HMAC(secret, "$timestamp:$webhookId:$body")`
- **Headers:** `X-Webhook-Timestamp`, `X-Webhook-Id`, `X-Webhook-Signature`
- **Replay protection:**
  - Окно времени: ±300 сек (`WEBHOOK_MAX_AGE_SECONDS`)
  - Дедупликация: `X-Webhook-Id` сохраняется в `processed_webhooks` (PK)
- **Сравнение:** `MessageDigest.isEqual` (constant-time, защита от timing-атак)

При ошибке платежа (например, `PAYMENT_NOT_FOUND`) запись вебхука удаляется
из `processed_webhooks`, позволяя повторную обработку после исправления.

## CORS

`Application.kt:148`:

- `CORS_ALLOW_ALL=true` → `anyHost()`, **только** при `APP_ENV=local` или `test`.
  В production — отказ включения с ошибкой в лог.
- `ALLOWED_ORIGINS` — список через запятую, парсинг scheme + host
- Разрешённые заголовки: `Authorization`, `Content-Type`
- Разрешённые методы: `DELETE`, `PATCH`, `PUT` (+ стандартные)

## Загрузка файлов (аватары)

`Routes.kt:102` — `PUT /users/me/avatar`:

- **Лимит размера:** 5 МБ (`AVATAR_MAX_BYTES`), проверка по `Content-Length`
  и потоковое чтение с лимитом
- **Тип файла:** проверка Content-Type (`image/*`) и magic bytes
  (PNG, JPEG, GIF, WebP)
- **Имя файла:** генерируется сервером (UUID), предотвращает path traversal
- **Путь:** `/uploads/users/{userId}/{uuid}.{ext}`

## Раздача файлов

`Application.kt:282` — `GET /uploads/{path...}`:

- **Path traversal защита:** `normalize()` + `startsWith(uploadsRoot)`
- **Публичные файлы:** всё, кроме `/users/`
- **Аватары (`/uploads/users/`):** требуют JWT, проверка владельца
  (`pathUserId == tokenSubject` или admin)

## Admin-авторизация

`requireAdmin()` (`Routes.kt:396`):

- **Keycloak-режим:** роль `admin` из `realm_access.roles` или
  `resource_access[clientId].roles` JWT
- **Локальный режим:** флаг `is_admin` из БД
- **Бутстрап admin:** первый регистрант с email из `ADMIN_EMAILS` получает
  `is_admin=true`, если в БД нет админов. Защита от race condition —
  partial unique index `users_admin_unique_idx` (V14).

## Идемпотентность

`POST /orders` и `POST /cart/items` поддерживают заголовок `Idempotency-Key`:

- Ключ хранится в `idempotency_keys` (PK: `key + user_id + endpoint`)
- При повторном запросе возвращается оригинальный ответ
- TTL — 24 часа, очистка фоновой задачей
- При создании заказа используется `SAVEPOINT` + retry при `23505` (unique violation)

## Защита от SQL-инъекций

- Все запросы через Exposed ORM используют параметризованные запросы
- Ручной SQL (`searchProducts`, `popularProducts`) — через `exec(sql, args)`
  с bound-параметрами (`VarCharColumnType`, `IntegerColumnType`)
- Поисковый запрос экранируется для LIKE: `\\` → `\\\\`, `%` → `\%`, `_` → `\_`

## Константы безопасности

| Константа | Значение | Описание |
| --- | --- | --- |
| `ACCESS_TOKEN_TTL_SECONDS` | 300 | TTL access-токена |
| `REFRESH_TOKEN_TTL_SECONDS` | 2 592 000 | TTL refresh-токена (30 дней) |
| `PIN_MAX_ATTEMPTS` | 5 | Попыток до блокировки PIN |
| `PIN_LOCKOUT_SECONDS` | 300 | Время блокировки PIN |
| `PIN_MAX_LOCK_COUNT` | 3 | Блокировок до удаления PIN |
| `PBKDF2_ITERATIONS` | 120 000 | Итераций PBKDF2 (legacy) |
| `AVATAR_MAX_BYTES` | 5 242 880 | Лимит размера аватара (5 МБ) |
| `WEBHOOK_MAX_AGE_SECONDS` | 300 | Окно времени вебхука |
| `WEBHOOK_TTL_SECONDS` | 360 | TTL записей в `processed_webhooks` |
| `IDEMPOTENCY_TTL_SECONDS` | 86 400 | TTL идемпотентных ключей (24 ч) |
| `RATE_WINDOW_SECONDS` | 60 | Окно rate limiter |
| `RATE_LIMIT_MAX_BUCKETS` | 100 000 | Лимит бакетов in-memory |
