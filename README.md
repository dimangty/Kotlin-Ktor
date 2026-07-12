# 🛒 ShopKMP

> Кроссплатформенный мобильный маркетплейс на Kotlin и Compose Multiplatform для iOS и Android.

ShopKMP — это учебный проект полноценного мобильного магазина с собственным backend на Ktor, авторизацией через Keycloak, корзиной, заказами, оплатами и мониторингом. Всё работает в едином Docker Compose-контуре и готово к запуску на локальной машине.

---

## 🚀 Технологический стек

| Клиент | Backend | Инфраструктура | Инструменты |
| --- | --- | --- | --- |
| Kotlin 2.3 | Ktor 3.5 | PostgreSQL 16 | Docker Compose |
| Compose Multiplatform | Netty | Keycloak 26 | OpenSearch 2 |
| Koin | Exposed + Flyway | Redis 7 | Fluent Bit |
| kotlinx.serialization | Argon2id (PIN) | OpenSearch Dashboards | GitHub Actions |
| ViewModel | JWT + JWKS | Swagger UI | detekt |

---

## 📱 Скриншоты и схемы

### Эскизы фронтенда (Android / iOS)

![Эскиз экранов ShopKMP](docs/images/frontend-sketch.png)

### Архитектура системы

![Архитектура ShopKMP](docs/images/architecture.png)

### Схема базы данных

![Схема БД ShopKMP](docs/images/db-schema.png)

---

## 📚 API документация

После запуска backend интерфейс Swagger UI доступен по адресу:

**🔗 [http://localhost:8080/swagger](http://localhost:8080/swagger)**

Спецификация OpenAPI: `http://localhost:8080/openapi.json`

Техническая документация backend (архитектура, API, БД, безопасность, конфигурация, развёртывание, тестирование): **[doc/backend/README.md](doc/backend/README.md)**

---

## ⚡ Быстрый старт

```bash
# macOS / Linux: увеличиваем лимит памяти для OpenSearch
sudo sysctl -w vm.max_map_count=262144

# Запускаем весь контур
docker compose up --build
```

После старта:

- Backend API: [http://localhost:8080](http://localhost:8080)
- Swagger UI: [http://localhost:8080/swagger](http://localhost:8080/swagger)
- Keycloak: [http://localhost:8180](http://localhost:8180)
- OpenSearch Dashboards: [http://localhost:5601](http://localhost:5601)

Проверка:

```bash
curl http://localhost:8080/health
curl http://localhost:8080/api/v1/categories
```

---

## 🎯 Что решает проект

- Сокращает время на повторяющиеся покупки.
- Даёт единый мобильный опыт на iOS и Android.
- Позволяет быстро найти товар через каталог, поиск и подборки.
- Упрощает оформление заказа и контроль его статуса.

## 👤 Целевая аудитория

| Сегмент | Портрет | Цель использования | Боли |
| --- | --- | --- | --- |
| Молодой профессионал | 25-35 лет, живет в городе, активно пользуется смартфоном | Купить нужные товары за 3-5 минут по дороге или между делами | Нет времени на длинные сценарии покупки, раздражают перегруженные интерфейсы |
| Родитель | 30-45 лет, заказывает товары для семьи | Быстро собрать корзину из типовых товаров и выбрать удобную доставку | Сложно повторять одни и те же заказы, неудобно сравнивать товары |
| Пользователь 50+ | 50-70 лет, осторожно относится к онлайн-покупкам | Заказать понятным и безопасным способом без лишних шагов | Мелкие элементы, сложная регистрация, неочевидные статусы заказа |

## ✅ MVP сценарии

1. Регистрация и вход через email/пароль (Keycloak).
2. Создание PIN-кода после первого входа.
3. Быстрый вход по PIN на повторных запусках.
4. Просмотр каталога и поиск товаров.
5. Корзина и оформление заказа.
6. История заказов и статусы.
7. Профиль и управление адресами.
8. Отзывы на товары после покупки.

## ❌ Вне MVP

- Программа лояльности
- Встроенный чат с поддержкой
- Рекомендательная система на ML
- Push-уведомления в реальном времени
- Офлайн-режим

---

## 🏗️ Архитектурное видение

Клиентское приложение построено по принципам **Clean Architecture** (слои Presentation → Domain → Data с общим кодом в Compose Multiplatform). Инфраструктура разбита на уровни:

1. **Compose Multiplatform app** — общий UI-слой и бизнес-логика клиентского приложения для iOS/Android.
2. **Backend API** — слой прикладных сценариев: каталог, корзина, заказы, профиль, поиск.
3. **Infrastructure** — PostgreSQL для транзакционных данных, отдельный PostgreSQL для Keycloak, Keycloak для авторизации, OpenSearch для мониторинга и поиска.
4. **Observability** — Fluent Bit собирает логи приложения и доставляет их в OpenSearch; OpenSearch Dashboards используется для просмотра логов и метрик.

Файл со схемой draw.io (редактируемый): [docs/shopkmp-architecture.drawio](docs/shopkmp-architecture.drawio)

### Дополнительные диаграммы

- **Схема базы данных (ERD)** — таблицы PostgreSQL, ключи и связи: [docs/images/db-schema.png](docs/images/db-schema.png)
- **Оформление заказа и оплата** — последовательность вызовов API: [docs/images/sequence-checkout.png](docs/images/sequence-checkout.png)
- **Запуск приложения и восстановление авторизации** — вход по PIN, token exchange и загрузка стартового состояния: [docs/images/sequence-launch.png](docs/images/sequence-launch.png)

---

## 🛠️ Backend API

Backend предоставляет REST API (`/api/v1`), защищённое JWT-токенами Keycloak. Все методы, кроме auth и публичного каталога, требуют заголовок `Authorization: Bearer <access_token>`.

Ошибки возвращаются в едином формате:

```json
{
  "error": {
    "code": "PRODUCT_NOT_FOUND",
    "message": "Товар с id=42 не найден",
    "traceId": "b8f3c1..."
  }
}
```

### Основные домены

| Домен | Endpoint | Описание |
| --- | --- | --- |
| Auth | `/api/v1/auth/*` | Регистрация, логин, refresh, logout |
| PIN | `/api/v1/auth/pin/*` | Установка, вход, смена, отзыв PIN |
| Users | `/api/v1/users/me/*` | Профиль, аватар, смена пароля |
| Categories | `/api/v1/categories` | Каталог категорий |
| Products | `/api/v1/products/*` | Товары, поиск, популярное |
| Cart | `/api/v1/cart/*` | Корзина пользователя |
| Orders | `/api/v1/orders/*` | История и отмена заказов |
| Addresses | `/api/v1/addresses/*` | Адреса доставки |
| Payments | `/api/v1/payments/*` | Оплата, webhook, возврат |
| Reviews | `/api/v1/products/{id}/reviews` | Отзывы на товары |

Подробные контракты, примеры запросов и поля сущностей описаны в Swagger UI после запуска приложения:
**[http://localhost:8080/swagger](http://localhost:8080/swagger)**

---

## 🧪 Инфраструктура запуска

В репозитории подготовлены:

- `backend` — Kotlin/JVM backend-модуль на Ktor + Netty;
- `docker/backend/Dockerfile` — мульти-стейдж сборка backend;
- `docker/keycloak/Dockerfile` — кастомный образ Keycloak с curl/openssl;
- `docker-compose.yml` — локальное окружение проекта;
- сервисы `postgres`, `keycloak-db`, `keycloak`, `redis`, `opensearch`, `opensearch-dashboards`, `fluent-bit`.

Контейнер `app` поднимает реальный Kotlin backend на Ktor с endpoint `GET /health` и REST API `/api/v1` по контракту выше: auth/PIN, профиль, категории, товары, корзина, заказы, адреса, платежи и отзывы. Бизнес-данные хранятся в PostgreSQL через слой Exposed ORM с Flyway-миграциями. Access-логи и ошибки приложения пишутся в JSON-файлы, которые **Fluent Bit** читает и отправляет в **OpenSearch** — так демонстрируется рабочий конвейер мониторинга (аналог ELK: сбор → хранение → визуализация).

### Порты локального окружения

| Сервис | URL / порт | Назначение |
| --- | --- | --- |
| Backend API | `http://localhost:8080` | Kotlin/Ktor REST API |
| Swagger UI | `http://localhost:8080/swagger` | Интерактивная документация API |
| PostgreSQL (app) | `localhost:5432` | Основная БД |
| PostgreSQL (Keycloak) | внутренний | Хранилище Keycloak |
| Keycloak | `http://localhost:8180` | Авторизация пользователей |
| Redis | `localhost:6379` | Rate limiting |
| OpenSearch | `http://localhost:9200` | Поиск и мониторинг (хранилище логов) |
| OpenSearch Dashboards | `http://localhost:5601` | Визуализация данных мониторинга |
| Fluent Bit | внутренний | Сбор и доставка логов в OpenSearch |

### Запуск

```bash
# Быстрая проверка backend без Docker
./gradlew :backend:installDist
PORT=8080 ACCESS_LOG_PATH=/tmp/shopkmp.access.log backend/build/install/backend/bin/backend

# Linux: OpenSearch требует увеличенного лимита карт памяти
sudo sysctl -w vm.max_map_count=262144

# Полный инфраструктурный контур
docker compose up --build
```

### Проверка

```bash
# Healthcheck
curl http://localhost:8080/health

# Публичный категории
curl http://localhost:8080/api/v1/categories

# Публичный список товаров
curl http://localhost:8080/api/v1/products

# Swagger UI
open http://localhost:8080/swagger
```

### Проверка конвейера логов

Вызовите несколько раз `http://localhost:8080/health`, затем в OpenSearch Dashboards (`http://localhost:5601`) создайте index pattern `shopkmp-logs-*` и увидите access-логи приложения. Либо проверьте напрямую:

```bash
curl "http://localhost:9200/_cat/indices?v" | grep shopkmp
```

---

## 📄 Лицензия

Проект разработан в учебных целях.
