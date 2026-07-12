# Развёртывание и инфраструктура

## Docker Compose

Полный инфраструктурный контур описан в `docker-compose.yml` (корень репозитория).

### Сервисы

| Сервис | Образ | Порт | Назначение |
| --- | --- | --- | --- |
| `app` | Сборка из `docker/backend/Dockerfile` | `127.0.0.1:8080` | Backend API (Ktor + Netty) |
| `postgres` | `postgres:16-alpine` | `127.0.0.1:5432` | Основная БД |
| `keycloak-db` | `postgres:16-alpine` | внутренний | БД Keycloak |
| `keycloak` | Сборка из `docker/keycloak/Dockerfile` | `127.0.0.1:8443` | Авторизация (TLS) |
| `redis` | `redis:7-alpine` | `127.0.0.1:6379` | Rate limiting |
| `opensearch` | `opensearchproject/opensearch:2.18.0` | `127.0.0.1:9200` | Поиск + хранилище логов |
| `opensearch-dashboards` | `opensearchproject/opensearch-dashboards:2.18.0` | `127.0.0.1:5601` | Визуализация логов |
| `fluent-bit` | `fluent/fluent-bit:3.1.9` | внутренний | Сбор логов → OpenSearch |

### Зависимости запуска

```
app depends_on:
  postgres (service_healthy)
  keycloak (service_healthy)
  opensearch (service_started)

keycloak depends_on:
  keycloak-db (service_healthy)

opensearch-dashboards depends_on:
  opensearch (service_healthy)

fluent-bit depends_on:
  opensearch (service_healthy)
  app (service_started)
```

### Volumes

| Volume | Назначение |
| --- | --- |
| `postgres_data` | Данные PostgreSQL (app) |
| `keycloak_postgres_data` | Данные PostgreSQL (Keycloak) |
| `opensearch_data` | Индексы OpenSearch |
| `app_logs` | Логи приложения (`/var/log/shopkmp`) |
| `uploads_data` | Загруженные файлы (`/var/uploads/shopkmp`) |
| `keycloak_tls` | TLS-сертификаты Keycloak |
| `fluentbit_state` | Состояние Fluent Bit |

### Сеть

Все сервисы в bridge-сети `shopkmp-network`. Взаимодействие по именам
сервисов (например, `postgres`, `keycloak`, `redis`, `opensearch`).

---

## Dockerfile backend

`docker/backend/Dockerfile` — мульти-стейдж сборка:

### Stage 1: builder

```dockerfile
FROM gradle:8.14.3-jdk21 AS builder
```

- Копирует `build.gradle.kts`, `gradle/`, `gradlew`, `backend/`
- Запускает `./gradlew :backend:installDist --no-daemon`
- Результат: `backend/build/install/backend/` (скрипты + JAR + зависимости)

### Stage 2: runtime

```dockerfile
FROM eclipse-temurin:21-jre-alpine
```

- Устанавливает `fontconfig`, `ttf-dejavu` (для AWT-генерации изображений)
- Создаёт непривилегированного пользователя `app` (UID 10001)
- Создаёт директории: `/var/log/shopkmp`, `/var/uploads/shopkmp`, `/opt/app`
- Копирует `install/backend` в `/app`
- Копирует `entrypoint.sh`
- `USER app` — запуск от непривилегированного пользователя
- `EXPOSE 8080`
- `HEALTHCHECK` — `wget /health/ready` каждые 30 сек

### entrypoint.sh

`docker/backend/entrypoint.sh` — настраивает truststore для TLS-соединения
с Keycloak (импорт self-signed сертификата в JKS).

---

## .env

Секреты передаются через `.env` файл (gitignored). Шаблон — `.env.example`.

Обязательные переменные (fail-fast `:?error`):

| Переменная | Описание |
| --- | --- |
| `POSTGRES_PASSWORD` | Пароль PostgreSQL (app) |
| `KEYCLOAK_DB_PASSWORD` | Пароль PostgreSQL (Keycloak) |
| `KEYCLOAK_ADMIN_PASSWORD` | Пароль admin Keycloak |
| `KEYCLOAK_REALM_ADMIN_PASSWORD` | Пароль realm-admin пользователя |
| `KEYCLOAK_CLIENT_SECRET` | Secret клиента `shopkmp-backend` |
| `KEYCLOAK_PIN_EXCHANGE_SECRET` | Secret клиента `shopkmp-pin-exchange` |
| `PAYMENT_WEBHOOK_SECRET` | Секрет для HMAC-подписи вебхуков |

---

## Запуск

### Полный контур (Docker Compose)

```bash
# Linux: OpenSearch требует увеличенного лимита карт памяти
sudo sysctl -w vm.max_map_count=262144

# Запуск
docker compose up --build
```

### Локальный запуск backend (без Docker)

```bash
./gradlew :backend:installDist
PORT=8080 \
ACCESS_LOG_PATH=/tmp/shopkmp.access.log \
APP_ENV=local \
backend/build/install/backend/bin/backend
```

Без `POSTGRES_HOST` → H2 in-memory. Без `KEYCLOAK_URL` → нужно
`AUTH_BACKEND=local`.

---

## Проверка

```bash
# Healthcheck (liveness)
curl http://localhost:8080/health

# Readiness (с пингом БД)
curl http://localhost:8080/health/ready

# Публичные категории
curl http://localhost:8080/api/v1/categories

# Публичные товары
curl http://localhost:8080/api/v1/products

# Swagger UI
open http://localhost:8080/swagger

# OpenAPI спецификация
curl http://localhost:8080/openapi.json
```

---

## Конвейер логов

```
Application (Ktor)
    ↓ пишет JSON access-логи в /var/log/shopkmp/shopkmp.access.log
Fluent Bit (читает файл)
    ↓ отправляет в OpenSearch
OpenSearch (индекс shopkmp-logs-*)
    ↓
OpenSearch Dashboards (визуализация)
```

### Проверка логов

1. Вызовите несколько раз `http://localhost:8080/health`
2. Откройте OpenSearch Dashboards: `http://localhost:5601`
3. Создайте index pattern `shopkmp-logs-*`
4. Проверьте напрямую:
   ```bash
   curl "http://localhost:9200/_cat/indices?v" | grep shopkmp
   ```

---

## Keycloak

### Конфигурация

- Образ: кастомный `docker/keycloak/Dockerfile` (Keycloak 26 + curl/openssl)
- Режим: `start` (production) с TLS (self-signed сертификат)
- Порт: `8443` (HTTPS), HTTP отключён
- Realm: `shopkmp` (импортируется из `realm-export.json` через `entrypoint.sh`)
- БД: отдельный PostgreSQL (`keycloak-db`)

### Клиенты

| Клиент | Тип | Назначение |
| --- | --- | --- |
| `shopkmp-backend` | confidential | Основной клиент (password grant, admin API) |
| `shopkmp-pin-exchange` | confidential | Token exchange для PIN-входа (low-privilege) |
| `shopkmp-mobile` | public | Для будущих mobile-direct потоков |

### Realm-экспорт

`docker/keycloak/realm-export.json` — шаблон realm. Секреты подставляются
через `entrypoint.sh` (sed-замена из переменных окружения). В коммите нет
хардкоженных секретов.

---

## OpenSearch

### Конфигурация

- Образ: `opensearchproject/opensearch:2.18.0`
- Режим: `single-node`
- Security plugin: **отключён** (`DISABLE_SECURITY_PLUGIN=true`) —
  **только для локальной разработки**
- Память: `-Xms512m -Xmx512m`
- `bootstrap.memory_lock: true` (требует `vm.max_map_count=262144` на Linux)

### Индекс `products`

Маппинг (`OpenSearchClient.kt:168`):

```json
{
  "settings": { "number_of_shards": 1, "number_of_replicas": 0 },
  "mappings": {
    "properties": {
      "name": { "type": "text" },
      "description": { "type": "text" },
      "category": { "type": "keyword" },
      "price": { "type": "double" }
    }
  }
}
```

Поиск: `multi_match` по `name^3`, `description`.

---

## Redis

- Образ: `redis:7-alpine`
- Используется только для rate limiting (`AuthRateLimiter`)
- Если `REDIS_URL` не задан → in-memory fallback

---

## Порты локального окружения

| Сервис | URL | Назначение |
| --- | --- | --- |
| Backend API | `http://localhost:8080` | REST API |
| Swagger UI | `http://localhost:8080/swagger` | Документация API |
| PostgreSQL (app) | `localhost:5432` | Основная БД |
| Keycloak | `https://localhost:8443` | Авторизация (TLS) |
| Redis | `localhost:6379` | Rate limiting |
| OpenSearch | `http://localhost:9200` | Поиск + логи |
| OpenSearch Dashboards | `http://localhost:5601` | Визуализация |

Все порты привязаны к `127.0.0.1` (не доступны извне).
