# Конфигурация

## AppConfig

`AppConfig.fromEnvironment()` (`AppConfig.kt:12`) — читает конфигурацию при
старте. Источники: переменные окружения и system properties (через `-D`).

| Поле | Источник | По умолчанию | Описание |
| --- | --- | --- | --- |
| `isTest` | `-Dshopkmp.test=true` | false | Тестовый режим |
| `authBackend` | `-Dshopkmp.auth.backend` / `AUTH_BACKEND` | `keycloak` | Режим аутентификации (`keycloak` или `local`) |
| `adminEmails` | `-Dshopkmp.admin.emails` / `ADMIN_EMAILS` | пусто | Email'ы для бутстрапа admin (через запятую) |
| `webhookSecret` | `PAYMENT_WEBHOOK_SECRET` | — | Секрет для HMAC-подписи вебхуков |
| `appEnv` | `APP_ENV` / `-Dapp.env` | пусто | Окружение (`local`, `test`, `production`) |
| `rateLimitEnabled` | `-Dshopkmp.rateLimit.enabled` / `RATE_LIMIT_ENABLED` | `!isTest` | Включение rate limiter |

---

## Переменные окружения

### Сервер

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `PORT` | `8080` | Порт HTTP-сервера |
| `APP_ENV` | — | Окружение: `local`, `test`, `production` |
| `APP_NAME` | — | Имя приложения |
| `PUBLIC_BASE_URL` | — | Базовый URL (для OpenAPI) |

### База данных

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `DATABASE_URL` | — | JDBC URL (приоритет 1) |
| `JDBC_DATABASE_URL` | — | JDBC URL (приоритет 2) |
| `POSTGRES_HOST` | — | Хост PostgreSQL (для сборки URL) |
| `POSTGRES_PORT` | `5432` | Порт PostgreSQL |
| `POSTGRES_DB` | `shopkmp` | Имя БД |
| `POSTGRES_USER` | `shopkmp` | Пользователь БД |
| `POSTGRES_PASSWORD` | **обязательно** | Пароль БД (fail-fast) |

Если ни один URL не задан и `APP_ENV=local` или тест → H2 in-memory.

### Keycloak

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `KEYCLOAK_URL` | — | URL Keycloak (если задан — Keycloak-режим) |
| `KEYCLOAK_REALM` | `shopkmp` | Имя realm |
| `KEYCLOAK_CLIENT_ID` | `shopkmp-backend` | Client ID основного клиента |
| `KEYCLOAK_CLIENT_SECRET` | — | Secret основного клиента (для admin API) |
| `KEYCLOAK_PIN_EXCHANGE_CLIENT_ID` | — | Client ID для token exchange |
| `KEYCLOAK_PIN_EXCHANGE_SECRET` | — | Secret для token exchange |

Если `KEYCLOAK_URL` не задан → локальный режим (`AUTH_BACKEND=local`).

### Аутентификация (локальный режим)

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `LOCAL_JWT_SECRET` | случайный | Секрет для HS256. Если не задан и `APP_ENV` не `local`/`test` — fail-fast |
| `AUTH_BACKEND` | `keycloak` | `local` для локального режима без Keycloak |

### Redis (rate limiter)

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `REDIS_URL` | — | URL Redis (`redis://host:port`). Если не задан — in-memory |
| `TRUSTED_PROXIES` | — | IP-адреса trusted-прокси через запятую (для `X-Forwarded-For`) |

### OpenSearch

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `OPENSEARCH_URL` | `http://localhost:9200` | URL OpenSearch |

### Логирование

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `ACCESS_LOG_PATH` | — | Путь к файлу access-логов (JSON lines) |
| `ADMIN_AUDIT_LOG_PATH` | — | Путь к файлу admin-аудита (JSON lines) |

Если путь не задан — логи не пишутся (компонент no-op).

### Файлы

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `UPLOADS_DIR` | `uploads` | Директория для загруженных файлов |

### CORS

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `CORS_ALLOW_ALL` | `false` | Разрешить все origins (только `APP_ENV=local`/`test`) |
| `ALLOWED_ORIGINS` | — | Список разрешённых origins через запятую |

### Платежи

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `PAYMENT_WEBHOOK_SECRET` | — | Секрет для HMAC-подписи вебхуков (обязателен для вебхуков) |

### Фоновые задачи

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `ORDER_EXPIRY_MINUTES` | `15` | Минуты до отмены `CREATED` + `PENDING` заказа |
| `ORDER_AUTHORIZED_EXPIRY_MINUTES` | `120` | Минуты до отмены `CREATED` + `AUTHORIZED` заказа |

### Admin

| Переменная | По умолчанию | Описание |
| --- | --- | --- |
| `ADMIN_EMAILS` | — | Email'ы для бутстрапа admin через запятую |

---

## System properties (для тестов)

| Свойство | Описание |
| --- | --- |
| `-Dshopkmp.test=true` | Тестовый режим (отключает rate limiter по умолчанию, `anyAdminExistsInDb` возвращает false) |
| `-Dshopkmp.auth.backend=local` | Локальный режим аутентификации |
| `-Dshopkmp.admin.emails=admin@example.com` | Email'ы для бутстрапа admin |
| `-Dshopkmp.rateLimit.enabled=false` | Отключить rate limiter |
| `-Dapp.env=local` | Локальное окружение (разрешает H2, CORS_ALLOW_ALL) |
| `-DPAYMENT_WEBHOOK_SECRET=...` | Секрет вебхуков |
| `-DREDIS_URL=...` | URL Redis |
| `-DTRUSTED_PROXIES=...` | Trusted-прокси |

---

## Режимы запуска

### Production (Docker Compose)

```bash
docker compose up --build
```

Все переменные задаются в `docker-compose.yml` и `.env`. Секреты используют
`:?error` синтаксис — стек не стартует без них.

### Локальный запуск (без Docker)

```bash
./gradlew :backend:installDist
PORT=8080 \
ACCESS_LOG_PATH=/tmp/shopkmp.access.log \
APP_ENV=local \
backend/build/install/backend/bin/backend
```

Без `POSTGRES_HOST` и `APP_ENV=local` → H2 in-memory. Без `KEYCLOAK_URL`
нужно явно задать `AUTH_BACKEND=local`.

### Тесты

```bash
./gradlew :backend:test
```

Тесты устанавливают system properties:
- `-Dshopkmp.test=true`
- `-Dshopkmp.auth.backend=local`

Используется H2 in-memory. Rate limiter отключён по умолчанию.

---

## logback.xml

`src/main/resources/logback.xml`:

| Appender | Формат | Назначение |
| --- | --- | --- |
| `CONSOLE` | `%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n` | Консоль |
| `APP_JSON` | Logstash JSON (с `traceId` из MDC) | Файл `/var/log/shopkmp/shopkmp.app.log` |

Уровень логирования: `INFO`.

## psw4j.properties

`src/main/resources/psw4j.properties` — конфигурация password4j (параметры
Argon2: память, итерации, параллелизм).
