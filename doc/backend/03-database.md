# База данных

## Обзор

Основная БД — **PostgreSQL 16**. Доступ через **Exposed ORM** (0.61.0) с пулом
соединений **HikariCP** (7.0.2). Схема управляется **Flyway** (11.15.0) —
17 миграций (`V1`–`V17`) в `src/main/resources/db/migration/`.

Для локального запуска и тестов без PostgreSQL используется **H2** in-memory
(режим PostgreSQL). В H2 таблицы создаются через `SchemaUtils.create()`
(Exposed), а не через Flyway, т.к. миграции используют PostgreSQL-специфичный
синтаксис (`uuid-ossp`, `tsvector`, `pg_trgm`, `timestamptz`).

## Инициализация

`DatabaseFactory.init()` (`DatabaseFactory.kt:19`):

1. Определяет JDBC URL из `DATABASE_URL` / `JDBC_DATABASE_URL` / `POSTGRES_HOST`+`POSTGRES_PORT`+`POSTGRES_DB`
2. Если URL не задан и `APP_ENV=local` или тест — использует H2 in-memory
3. Если URL задан — запускает Flyway-миграции (`baselineOnMigrate=true`)
4. Создаёт HikariCP-пул (max 10 соединений, minIdle 2, `READ_COMMITTED`)

**Fail-fast:** если Flyway-миграция упала, приложение не стартует.

## Параметры пула (PostgreSQL)

| Параметр | Значение |
| --- | --- |
| `maximumPoolSize` | 10 |
| `minimumIdle` | 2 |
| `isAutoCommit` | false |
| `transactionIsolation` | `TRANSACTION_READ_COMMITTED` |
| `poolName` | `shopkmp-pool` |

## Параметры пула (H2 fallback)

| Параметр | Значение |
| --- | --- |
| `jdbcUrl` | `jdbc:h2:mem:shopkmp;DB_CLOSE_DELAY=-1;MODE=PostgreSQL` |
| `maximumPoolSize` | 5 |
| `isAutoCommit` | false |
| `poolName` | `shopkmp-h2-pool` |

---

## Таблицы

### users

Пользователи (покупатели).

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | UUID PK | Идентификатор |
| `email` | VARCHAR(255) UNIQUE | Email (нижний регистр) |
| `password_hash` | VARCHAR(512) | Хеш пароля (Argon2id), пусто в Keycloak-режиме |
| `full_name` | VARCHAR(255) | Полное имя |
| `phone` | VARCHAR(32) | Телефон в формате E.164 |
| `avatar_url` | TEXT | URL аватара (`/uploads/users/{id}/...`) |
| `default_address_id` | UUID FK → addresses | Адрес по умолчанию |
| `is_admin` | BOOLEAN | Флаг администратора |
| `created_at` | timestamptz | Дата создания |

**Индексы:** `users_email_idx` (unique), `users_admin_unique_idx` (partial, `WHERE is_admin = TRUE`)

### categories

Дерево категорий каталога.

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | UUID PK | Идентификатор |
| `name` | VARCHAR(255) | Название |
| `parent_id` | UUID FK → categories (SET NULL) | Родительская категория |
| `icon_url` | TEXT | URL иконки |
| `sort_order` | INT | Порядок сортировки |

### products

Товары каталога.

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | UUID PK | Идентификатор |
| `category_id` | UUID FK → categories (RESTRICT) | Категория |
| `name` | VARCHAR(255) | Название |
| `description` | TEXT | Описание |
| `price` | DECIMAL(12,2) | Цена |
| `discount_price` | DECIMAL(12,2) | Цена со скидкой (nullable) |
| `stock` | INT | Остаток на складе |
| `rating` | DOUBLE PRECISION | Средний рейтинг (nullable, пересчитывается) |
| `is_active` | BOOLEAN | Активен ли товар |
| `sold_last_30_days` | INT | Продаж за 30 дней (seed-данные) |
| `created_at` | timestamptz | Дата создания |
| `search_vector` | tsvector | Вектор полнотекстового поиска (V12) |

**Индексы:** `idx_products_category`, `idx_products_active`,
`idx_products_search_vector` (GIN), `idx_products_name_lower_trgm` (GIN),
`idx_products_description_lower_trgm` (GIN)

### product_images

Изображения товаров (один-ко-многим).

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | SERIAL PK | Идентификатор |
| `product_id` | UUID FK → products (CASCADE) | Товар |
| `url` | TEXT | Имя файла (→ `/images/products/{url}`) |
| `sort_order` | INT | Порядок отображения |

### cart_items

Позиции корзины (одна активная корзина на пользователя).

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | SERIAL PK | Идентификатор |
| `user_id` | UUID FK → users (CASCADE) | Пользователь |
| `product_id` | UUID FK → products (CASCADE) | Товар |
| `quantity` | INT | Количество |
| `price_snapshot` | DECIMAL(12,2) | Цена на момент добавления (обновляется) |

**Индексы:** `cart_items_user_product_idx` (unique, user_id + product_id),
`idx_cart_items_user`

### addresses

Адреса доставки.

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | UUID PK | Идентификатор |
| `user_id` | UUID FK → users (CASCADE) | Пользователь |
| `city` | VARCHAR(255) | Город |
| `street` | VARCHAR(255) | Улица |
| `house` | VARCHAR(64) | Дом |
| `apartment` | VARCHAR(64) | Квартира |
| `comment` | TEXT | Комментарий |

### orders

Заказы.

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | UUID PK | Идентификатор |
| `number` | INT UNIQUE | Номер заказа (из sequence) |
| `user_id` | UUID FK → users (CASCADE) | Пользователь |
| `status` | VARCHAR(32) | Статус (`CREATED`, `PAID`, ...) |
| `total_amount` | DECIMAL(12,2) | Сумма заказа |
| `delivery_address_id` | UUID FK → addresses (RESTRICT) | Адрес доставки |
| `payment_id` | UUID FK → payments (SET NULL, DEFERRABLE) | Платёж |
| `delivery_address_snapshot` | VARCHAR(512) | Снимок адреса на момент заказа |
| `created_at` | timestamptz | Дата создания |
| `comment` | TEXT | Комментарий к заказу |

**Индексы:** `idx_orders_user`, `idx_orders_status`

### order_items

Позиции заказа (снимок цен на момент заказа).

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | SERIAL PK | Идентификатор |
| `order_id` | UUID FK → orders (CASCADE) | Заказ |
| `product_id` | UUID | Товар (без FK — снимок) |
| `product_name` | VARCHAR(255) | Название товара на момент заказа |
| `quantity` | INT | Количество |
| `price_snapshot` | DECIMAL(12,2) | Цена на момент заказа |

**Индексы:** `idx_order_items_order`

### payments

Платежи.

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | UUID PK | Идентификатор |
| `order_id` | UUID FK → orders (CASCADE) | Заказ |
| `user_id` | UUID FK → users (CASCADE) | Пользователь |
| `method` | VARCHAR(32) | Способ оплаты (`CARD`, `SBP`, `ON_DELIVERY`) |
| `status` | VARCHAR(32) | Статус (`PENDING`, `AUTHORIZED`, ...) |
| `amount` | DECIMAL(12,2) | Сумма |
| `transaction_id` | VARCHAR(255) | ID транзакции |

**Индексы:** `idx_payments_order`

### reviews

Отзывы на товары.

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | UUID PK | Идентификатор |
| `user_id` | UUID FK → users (CASCADE) | Автор |
| `product_id` | UUID FK → products (CASCADE) | Товар |
| `rating` | INT (CHECK 1–5) | Оценка |
| `text` | TEXT | Текст отзыва |
| `created_at` | timestamptz | Дата создания |

**Индексы:** `reviews_user_product_idx` (unique), `idx_reviews_product`

### device_pins

PIN-коды устройств.

| Колонка | Тип | Описание |
| --- | --- | --- |
| `id` | UUID PK | Идентификатор |
| `user_id` | UUID FK → users (CASCADE) | Пользователь |
| `device_id` | UUID | Идентификатор устройства |
| `device_name` | VARCHAR(255) | Название устройства |
| `pin_hash` | TEXT | Хеш PIN (Argon2id) |
| `failed_attempts` | INT | Неудачные попытки (сбрасывается при блокировке) |
| `lock_count` | INT | Количество блокировок |
| `locked_until` | timestamptz | Блокировка до (nullable) |
| `created_at` | timestamptz | Дата создания |
| `last_used_at` | timestamptz | Последнее использование |

**Индексы:** `device_pins_user_device_idx` (unique), `device_pins_device_idx` (unique), `idx_device_pins_device`

### processed_webhooks

Защита от повторной обработки вебхуков (V8).

| Колонка | Тип | Описание |
| --- | --- | --- |
| `webhook_id` | VARCHAR(255) PK | ID вебхука |
| `processed_at` | timestamptz | Время обработки |

**Индексы:** `idx_processed_webhooks_at`

### idempotency_keys

Идемпотентные ключи для `POST /orders` и `POST /cart/items` (V13).

| Колонка | Тип | Описание |
| --- | --- | --- |
| `key` | VARCHAR(255) | Ключ идемпотентности |
| `user_id` | UUID FK → users (CASCADE) | Пользователь |
| `endpoint` | VARCHAR(64) | Эндпоинт (`POST /orders`, `POST /cart/items`) |
| `response_status` | INT | HTTP-статус оригинального ответа |
| `response_body` | TEXT | Тело оригинального ответа |
| `created_at` | timestamptz | Дата создания |

**PK:** `(key, user_id, endpoint)` — скоуп по пользователю и эндпоинту.

**Индексы:** `idx_idempotency_created`

---

## Sequence

`order_number_seq` (V4) — thread-safe генерация номеров заказов.
Начальное значение — 1042, инкремент — 1. Используется через
`SELECT NEXTVAL('order_number_seq')` в транзакции создания заказа.

---

## Внешние ключи

| FK | Таблица → Таблица | ON DELETE |
| --- | --- | --- |
| `categories.parent_id` | categories → categories | SET NULL |
| `products.category_id` | products → categories | RESTRICT |
| `product_images.product_id` | product_images → products | CASCADE |
| `cart_items.user_id` | cart_items → users | CASCADE |
| `cart_items.product_id` | cart_items → products | CASCADE |
| `addresses.user_id` | addresses → users | CASCADE |
| `orders.user_id` | orders → users | CASCADE |
| `orders.delivery_address_id` | orders → addresses | RESTRICT |
| `orders.payment_id` | orders → payments | SET NULL (DEFERRABLE) |
| `order_items.order_id` | order_items → orders | CASCADE |
| `payments.order_id` | payments → orders | CASCADE |
| `payments.user_id` | payments → users | CASCADE |
| `reviews.user_id` | reviews → users | CASCADE |
| `reviews.product_id` | reviews → products | CASCADE |
| `device_pins.user_id` | device_pins → users | CASCADE |
| `users.default_address_id` | users → addresses | SET NULL |
| `idempotency_keys.user_id` | idempotency_keys → users | CASCADE |

**Круговая зависимость** `orders ↔ payments` разрешена через `DEFERRABLE INITIALLY DEFERRED`
(миграция V6): заказ вставляется с `payment_id = NULL`, затем создаётся платёж,
затем `UPDATE orders SET payment_id = ...`.

---

## Flyway-миграции

| Версия | Файл | Описание |
| --- | --- | --- |
| V1 | `V1__create_tables.sql` | Создание всех таблиц, индексов, FK. Расширение `uuid-ossp` |
| V2 | `V2__seed_data.sql` | Начальные данные: 5 категорий, 5 товаров, 5 изображений |
| V3 | `V3__add_product_created_at.sql` | Колонка `products.created_at` для сортировки по новизне |
| V4 | `V4__order_number_sequence.sql` | Sequence `order_number_seq` (START 1042) |
| V5 | `V5__unique_device_pin_device_id.sql` | Unique index на `device_pins.device_id` |
| V6 | `V6__fix_orders_payment_fk.sql` | FK `orders.payment_id` → DEFERRABLE INITIALLY DEFERRED |
| V7 | `V7__timestamps_to_timestamptz.sql` | Конвертация `VARCHAR(64)` → `timestamptz` для всех временных меток |
| V8 | `V8__processed_webhooks.sql` | Таблица `processed_webhooks` для дедупликации вебхуков |
| V9 | `V9__nullable_rating.sql` | `products.rating` → nullable (null = нет отзывов) |
| V10 | `V10__cart_price_snapshot.sql` | Колонка `cart_items.price_snapshot` |
| V11 | `V11__product_search_trgm_index.sql` | Расширение `pg_trgm`, GIN-индексы для LIKE-поиска |
| V12 | `V12__product_search_tsvector.sql` | Колонка `search_vector`, триггер, GIN-индекс для FTS |
| V13 | `V13__idempotency_keys.sql` | Таблица `idempotency_keys` |
| V14 | `V14__admin_unique_partial_index.sql` | Partial unique index `users(is_admin) WHERE is_admin = TRUE` |
| V15 | `V15__unique_idempotency_key.sql` | Unique index на `idempotency_keys(key)` (позже удалён в V17) |
| V16 | `V16__order_delivery_address_snapshot.sql` | Колонка `orders.delivery_address_snapshot` |
| V17 | `V17__drop_global_idempotency_key_index.sql` | Удаление глобального unique index из V15 (скоуп по user+endpoint) |

---

## Seed-данные (V2)

### Категории

| ID | Название | Родитель |
| --- | --- | --- |
| `11111111-...` | Электроника | — |
| `22222222-...` | Дом | — |
| `33333333-...` | Спорт | — |
| `44444444-...` | Дети | — |
| `55555555-...` | Наушники | Электроника |

### Товары

| ID | Название | Категория | Цена | Скидка | Остаток | Рейтинг |
| --- | --- | --- | --- | --- | --- | --- |
| `aaaaaaaa-...a1` | Беспроводные наушники | Наушники | 4990 | — | 18 | 4.7 |
| `aaaaaaaa-...a2` | Кухонный блендер | Дом | 6490 | — | 9 | 4.6 |
| `aaaaaaaa-...a3` | Фитнес-браслет | Спорт | 3990 | 3490 | 24 | 4.5 |
| `aaaaaaaa-...a4` | Детский рюкзак | Дети | 2490 | — | 31 | 4.8 |
| `aaaaaaaa-...a5` | Настольная лампа | Дом | 1990 | — | 45 | 4.4 |

---

## Полнотекстовый поиск

Реализован в миграции V12:

- Колонка `products.search_vector` (tsvector)
- Триггер `trg_products_search_vector` обновляет вектор при INSERT/UPDATE
  `name`/`description`: `setweight(name, 'A') || setweight(description, 'B')`
- Конфигурация `'russian'` — русская стемматизация
- GIN-индекс `idx_products_search_vector`
- Запрос: `websearch_to_tsquery('russian', ?)` + `ts_rank` для сортировки

Дополнительно (V11): `pg_trgm` GIN-индексы на `LOWER(name)` и `LOWER(description)`
для fallback-поиска через `LIKE`.

---

## Соответствие Exposed-таблиц

Файл `Tables.kt` определяет Exposed-объекты для всех таблиц. Внешние ключи
через `reference()` соответствуют Flyway-миграции V1. Круговые FK
(`orders ↔ payments`) в Exposed описаны как plain `uuid` (без `reference()`),
т.к. Exposed не поддерживает DEFERRABLE. Временные метки — `timestamp()`
(java-time), соответствуют `timestamptz` (V7).
