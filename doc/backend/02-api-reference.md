# API Reference

Базовый путь: `/api/v1`. Формат — JSON. Спецификация OpenAPI доступна на
`GET /openapi.json`, интерактивный Swagger UI — на `GET /swagger`.

## Аутентификация

Все защищённые эндпоинты требуют заголовок:

```
Authorization: Bearer <access_token>
```

Токен — JWT, выпущенный Keycloak (проверка подписи через JWKS) или локальным
`TokenService` (HS256, для тестов). Публичные эндпоинты (auth, каталог, вебхук)
не требуют токена.

Admin-эндпоинты дополнительно требуют роль `admin` в JWT (`realm_access.roles`
или `resource_access[clientId].roles`).

## Идемпотентность

Эндпоинты `POST /cart/items` и `POST /orders` поддерживают заголовок
`Idempotency-Key`. При повторном запросе с тем же ключом возвращается
оригинальный ответ. Ключи хранятся в таблице `idempotency_keys` (TTL 24 часа),
скоуп — `(key, user_id, endpoint)`.

---

## Auth

### POST /api/v1/auth/register

Регистрация нового пользователя. Публичный.

**Request:**
```json
{
  "email": "user@example.com",
  "password": "S3cret!pass",
  "fullName": "Ivan Petrov",
  "phone": "+79130000000"
}
```

**Response:** `201 Created`
```json
{
  "userId": "uuid",
  "accessToken": "eyJ...",
  "refreshToken": "eyJ...",
  "expiresIn": 300
}
```

**Ошибки:** `400 VALIDATION_ERROR`, `409 EMAIL_ALREADY_EXISTS`

### POST /api/v1/auth/login

Вход по email/паролю. Публичный.

**Request:**
```json
{ "email": "user@example.com", "password": "S3cret!pass" }
```

**Response:** `200 OK` — `TokenResponse`

**Ошибки:** `401 INVALID_CREDENTIALS`, `423 ACCOUNT_LOCKED`

### POST /api/v1/auth/refresh

Обновление access-токена. Публичный.

**Request:**
```json
{ "refreshToken": "eyJ..." }
```

**Response:** `200 OK` — `TokenResponse`

**Ошибки:** `401 INVALID_REFRESH_TOKEN`, `401 REFRESH_TOKEN_EXPIRED`

### POST /api/v1/auth/logout

Выход. Требует авторизации.

**Request (body опциональный):**
```json
{ "refreshToken": "eyJ..." }
```

**Response:** `204 No Content`

### GET /api/v1/auth/session

Текущая сессия пользователя. Требует авторизации.

**Query:** `?deviceId={uuid}` (опционально — для проверки PIN)

**Response:** `200 OK`
```json
{
  "user": { "id": "...", "email": "...", "fullName": "...", "phone": "...", "avatarUrl": null, "defaultAddressId": null, "createdAt": "..." },
  "device": { "pinEnabled": true },
  "cartItemsCount": 3
}
```

---

## PIN

### POST /api/v1/auth/pin

Установка PIN-кода на устройстве. Требует авторизации.

**Request:**
```json
{ "deviceId": "uuid", "deviceName": "Pixel 8", "pin": "4821" }
```

**Response:** `201 Created`

**Ошибки:** `400 VALIDATION_ERROR`, `409 PIN_ALREADY_SET`

### POST /api/v1/auth/pin/login

Вход по PIN. Публичный. В Keycloak-режиме использует token exchange.

**Request:**
```json
{ "deviceId": "uuid", "pin": "4821" }
```

**Response:** `200 OK` — `TokenResponse`

**Ошибки:** `401 INVALID_PIN` (с `details.attemptsLeft`), `423 PIN_LOCKED`
(с `details.lockedUntil`)

### PUT /api/v1/auth/pin

Смена PIN. Требует авторизации.

**Request:**
```json
{ "deviceId": "uuid", "currentPin": "4821", "newPin": "7290" }
```

**Response:** `204 No Content`

### DELETE /api/v1/auth/pin?deviceId={uuid}

Удаление PIN. Требует авторизации.

**Response:** `204 No Content`

### GET /api/v1/auth/pin/devices

Список устройств с установленным PIN. Требует авторизации.

**Response:** `200 OK`
```json
[
  {
    "deviceId": "uuid",
    "deviceName": "Pixel 8",
    "createdAt": "...",
    "lastUsedAt": "...",
    "lockedUntil": null
  }
]
```

### DELETE /api/v1/auth/pin/devices/{deviceId}

Удаление PIN по deviceId. Требует авторизации.

**Response:** `204 No Content`

---

## Users

### GET /api/v1/users/me

Профиль текущего пользователя. Требует авторизации.

**Response:** `200 OK` — `UserDto`
```json
{
  "id": "uuid",
  "email": "user@example.com",
  "fullName": "Ivan Petrov",
  "phone": "+79130000000",
  "avatarUrl": "/uploads/users/{userId}/avatar.png",
  "defaultAddressId": "uuid",
  "createdAt": "2026-01-01T00:00:00Z"
}
```

### PUT /api/v1/users/me

Обновление профиля. Требует авторизации.

**Request:**
```json
{
  "fullName": "Ivan Petrov",
  "phone": "+79130000000",
  "defaultAddressId": "uuid"
}
```

**Response:** `200 OK` — `UserDto`

**Ошибки:** `400 VALIDATION_ERROR`, `400 EMAIL_CHANGE_NOT_ALLOWED`,
`404 ADDRESS_NOT_FOUND`

### PUT /api/v1/users/me/avatar

Загрузка аватара. Требует авторизации. Два режима:

**Multipart (`Content-Type: multipart/form-data`):**
- Поле `file` — изображение (PNG/JPEG/GIF/WebP)
- Лимит — 5 МБ
- Имя файла генерируется сервером (UUID)
- Валидация формата по magic bytes

**JSON (`Content-Type: application/json`):**
```json
{ "avatarUrl": "/uploads/users/{userId}/avatar.png" }
```

**Response:** `200 OK` — `UserDto`

**Ошибки:** `400 FILE_REQUIRED`, `400 INVALID_AVATAR_URL`,
`415 INVALID_FILE_TYPE`, `413 FILE_TOO_LARGE`

### POST /api/v1/users/me/change-password

Смена пароля. Требует авторизации.

**Request:**
```json
{ "oldPassword": "S3cret!pass", "newPassword": "N3wPass!word" }
```

**Response:** `204 No Content`

**Ошибки:** `400 VALIDATION_ERROR`, `401 INVALID_CREDENTIALS`

---

## Categories

### GET /api/v1/categories

Список корневых категорий. Публичный.

**Response:** `200 OK`
```json
[
  { "id": "uuid", "name": "Электроника", "parentId": null, "iconUrl": "/icons/electronics.svg", "sortOrder": 10 }
]
```

### GET /api/v1/categories/{id}

Категория по ID. Публичный.

**Response:** `200 OK` — `CategoryDto`

**Ошибки:** `404 CATEGORY_NOT_FOUND`

### GET /api/v1/categories/{id}/children

Дочерние категории. Публичный.

**Response:** `200 OK` — `[CategoryDto]`

---

## Products

### GET /api/v1/products

Список товаров с пагинацией и сортировкой. Публичный.

**Query:**
- `categoryId` — фильтр по категории (включая потомков)
- `page` — номер страницы (по умолчанию 0)
- `size` — размер страницы (по умолчанию 20, макс. 100)
- `sort` — `price_asc`, `price_desc`, `rating`, `new`, по умолчанию по имени

**Response:** `200 OK` — `PageResponse<ProductSummaryDto>`
```json
{
  "items": [
    {
      "id": "uuid",
      "categoryId": "uuid",
      "name": "Беспроводные наушники",
      "description": "...",
      "price": "4990",
      "discountPrice": null,
      "stock": 18,
      "rating": 4.7,
      "imageUrls": ["/images/products/headphones.jpg"],
      "reviewsCount": 0
    }
  ],
  "page": 0,
  "size": 20,
  "totalPages": 1,
  "totalItems": 5
}
```

### GET /api/v1/products/{id}

Детальная информация о товаре. Публичный. Только активные товары.

**Response:** `200 OK` — `ProductDto`

**Ошибки:** `404 PRODUCT_NOT_FOUND`

### GET /api/v1/products/search

Поиск товаров. Публичный.

**Query:**
- `q` — поисковый запрос
- `categoryId` — фильтр по категории
- `priceMin`, `priceMax` — фильтр по цене (с учётом скидки)
- `page`, `size` — пагинация

**Response:** `200 OK` — `PageResponse<ProductSummaryDto>`

### GET /api/v1/products/popular

Популярные товары. Публичный.

**Query:** `limit` — количество (по умолчанию 10, макс. 50)

**Response:** `200 OK` — `[ProductSummaryDto]`

### PATCH /api/v1/products/{id}/stock

Корректировка остатков. **Admin only.**

**Request:**
```json
{ "delta": -5 }
```

**Response:** `200 OK` — `ProductDto`

**Ошибки:** `403 FORBIDDEN`, `404 PRODUCT_NOT_FOUND`, `409 OUT_OF_STOCK`

---

## Admin Products

### POST /api/v1/admin/products

Создание товара. **Admin only.**

**Request:**
```json
{
  "categoryId": "uuid",
  "name": "Новый товар",
  "description": "Описание",
  "price": "1990",
  "discountPrice": null,
  "stock": 100,
  "imageUrls": ["photo1.jpg"]
}
```

**Response:** `201 Created` — `ProductDto`

### PUT /api/v1/admin/products/{id}

Обновление товара. **Admin only.** Все поля опциональны.

**Request:** — `UpdateProductRequest` (частичный)

**Response:** `200 OK` — `ProductDto`

### DELETE /api/v1/admin/products/{id}

Удаление товара. **Admin only.**

**Response:** `204 No Content`

---

## Cart

### GET /api/v1/cart

Текущая корзина. Требует авторизации.

**Response:** `200 OK` — `CartDto`
```json
{
  "id": "userId",
  "userId": "userId",
  "items": [
    {
      "productId": "uuid",
      "productName": "Беспроводные наушники",
      "quantity": 2,
      "priceSnapshot": "4990",
      "imageUrl": "/images/products/headphones.jpg",
      "isAvailable": true
    }
  ],
  "totalAmount": "9980",
  "updatedAt": "2026-01-01T00:00:00Z"
}
```

### POST /api/v1/cart/items

Добавление товара в корзину. Требует авторизации. Поддерживает `Idempotency-Key`.

**Request:**
```json
{ "productId": "uuid", "quantity": 2 }
```

**Response:** `200 OK` — `CartDto`

**Ошибки:** `400 INVALID_QUANTITY`, `404 PRODUCT_NOT_FOUND`,
`400 PRODUCT_INACTIVE`, `409 OUT_OF_STOCK`

### PATCH /api/v1/cart/items/{productId}

Обновление количества. `quantity <= 0` удаляет позицию. Требует авторизации.

**Request:**
```json
{ "quantity": 3 }
```

**Response:** `200 OK` — `CartDto`

### DELETE /api/v1/cart/items/{productId}

Удаление позиции. Требует авторизации.

**Response:** `200 OK` — `CartDto`

### DELETE /api/v1/cart

Очистка корзины. Требует авторизации.

**Response:** `204 No Content`

---

## Orders

### POST /api/v1/orders

Создание заказа из корзины. Требует авторизации. Поддерживает `Idempotency-Key`.

**Request:**
```json
{
  "deliveryAddressId": "uuid",
  "paymentMethod": "CARD",
  "comment": "Call before delivery"
}
```

`paymentMethod`: `CARD`, `SBP`, `ON_DELIVERY`

**Response:** `201 Created` — `OrderDto`
```json
{
  "id": "uuid",
  "number": 1042,
  "userId": "uuid",
  "status": "CREATED",
  "items": [
    {
      "productId": "uuid",
      "productName": "Беспроводные наушники",
      "quantity": 2,
      "priceSnapshot": "4990"
    }
  ],
  "totalAmount": "9980",
  "deliveryAddressId": "uuid",
  "deliveryAddress": "Moscow, Tver, 1, кв. 1",
  "paymentId": "uuid",
  "paymentMethod": "CARD",
  "createdAt": "2026-01-01T00:00:00Z",
  "comment": "Call before delivery"
}
```

**Ошибки:** `400 CART_IS_EMPTY`, `404 ADDRESS_NOT_FOUND`,
`404 PRODUCT_NOT_FOUND`, `400 PRODUCT_INACTIVE`, `409 OUT_OF_STOCK`

### GET /api/v1/orders

История заказов. Требует авторизации.

**Query:** `page`, `size`, `status` (фильтр по статусу)

**Response:** `200 OK` — `PageResponse<OrderDto>`

### GET /api/v1/orders/{id}

Заказ по ID. Требует авторизации. Проверка принадлежности пользователю.

**Response:** `200 OK` — `OrderDto`

**Ошибки:** `404 ORDER_NOT_FOUND`, `403 ORDER_FORBIDDEN`

### POST /api/v1/orders/{id}/status

Переход статуса заказа. **Admin only.** Строгий конечный автомат:
`PAID → ASSEMBLING → DELIVERING → COMPLETED`.

**Request:**
```json
{ "status": "ASSEMBLING" }
```

**Response:** `200 OK` — `OrderDto`

**Ошибки:** `403 FORBIDDEN`, `404 ORDER_NOT_FOUND`,
`409 INVALID_STATUS_TRANSITION`

### POST /api/v1/orders/{id}/cancel

Отмена заказа. Требует авторизации. Доступно для `CREATED` и `PAID`.
Возвращает остатки на склад, отменяет/возвращает платёж.

**Response:** `200 OK` — `OrderDto`

**Ошибки:** `404 ORDER_NOT_FOUND`, `403 ORDER_FORBIDDEN`,
`409 CANCEL_NOT_ALLOWED`

---

## Addresses

### GET /api/v1/addresses

Список адресов. Требует авторизации.

**Response:** `200 OK` — `[AddressDto]`

### POST /api/v1/addresses

Создание адреса. Требует авторизации. Первый адрес становится адресом
по умолчанию.

**Request:**
```json
{
  "city": "Moscow",
  "street": "Tverskaya",
  "house": "1",
  "apartment": "42",
  "comment": "Код домофона 1234"
}
```

**Response:** `201 Created` — `AddressDto`

### PUT /api/v1/addresses/{id}

Обновление адреса. Требует авторизации.

**Request:** — `UpsertAddressRequest`

**Response:** `200 OK` — `AddressDto`

### DELETE /api/v1/addresses/{id}

Удаление адреса. Требует авторизации. Запрет, если адрес используется
в активном заказе.

**Response:** `204 No Content`

**Ошибки:** `404 ADDRESS_NOT_FOUND`, `409 ADDRESS_IN_USE`

---

## Payments

### GET /api/v1/payments/{id}

Платёж по ID. Требует авторизации. Проверка принадлежности пользователю.

**Response:** `200 OK` — `PaymentDto`
```json
{
  "id": "uuid",
  "orderId": "uuid",
  "method": "CARD",
  "status": "AUTHORIZED",
  "amount": "9980",
  "transactionId": "pay-uuid"
}
```

### POST /api/v1/payments/{id}/confirm

Подтверждение платежа. Требует авторизации.

- `CARD`/`SBP` → статус `AUTHORIZED`, возвращает `paymentUrl`
- `ON_DELIVERY` → статус `CAPTURED`, заказ переходит в `PAID`

**Response:** `200 OK`
```json
{
  "paymentId": "uuid",
  "status": "AUTHORIZED",
  "paymentUrl": "https://payments.local/checkout/uuid"
}
```

**Ошибки:** `404 PAYMENT_NOT_FOUND`, `409 INVALID_PAYMENT_STATUS`

### POST /api/v1/payments/{id}/refund

Возврат платежа. **Admin only.** Доступно для `CAPTURED` и `AUTHORIZED`.
Отменяет заказ, возвращает остатки.

**Response:** `200 OK` — `PaymentDto`

**Ошибки:** `403 FORBIDDEN`, `404 PAYMENT_NOT_FOUND`,
`409 INVALID_PAYMENT_STATUS`

### POST /api/v1/payments/webhook

Вебхук от платёжного шлюза. Публичный, но требует HMAC-подпись.

**Headers:**
- `X-Webhook-Timestamp` — Unix-время (окно ±300 сек)
- `X-Webhook-Id` — уникальный ID вебхука (защита от дублей)
- `X-Webhook-Signature` — HMAC-SHA256 от `timestamp:webhookId:body`

**Request:**
```json
{
  "paymentId": "uuid",
  "status": "CAPTURED",
  "transactionId": "tx-123"
}
```

`status`: `CAPTURED` или `FAILED`

**Response:** `204 No Content` (успешно) или `409 ALREADY_PROCESSED` (дубль)

**Ошибки:** `401 INVALID_SIGNATURE`, `404 PAYMENT_NOT_FOUND`,
`409 INVALID_PAYMENT_STATUS`, `500 WEBHOOK_NOT_CONFIGURED`

---

## Reviews

### GET /api/v1/products/{id}/reviews

Список отзывов на товар. Публичный.

**Query:** `page`, `size`

**Response:** `200 OK` — `PageResponse<ReviewDto>`
```json
{
  "items": [
    {
      "id": "uuid",
      "userId": "uuid",
      "authorName": "Ivan Petrov",
      "productId": "uuid",
      "rating": 5,
      "text": "Great product!",
      "createdAt": "2026-01-01T00:00:00Z"
    }
  ],
  "page": 0,
  "size": 20,
  "totalPages": 1,
  "totalItems": 1
}
```

### POST /api/v1/products/{id}/reviews

Создание отзыва. Требует авторизации. Условия: товар активен, отзыв ещё
не оставлен, есть завершённый (`COMPLETED`) заказ с этим товаром.

**Request:**
```json
{ "rating": 5, "text": "Great product!" }
```

`rating`: 1–5, `text`: до 2000 символов.

**Response:** `201 Created` — `ReviewDto`

**Ошибки:** `400 VALIDATION_ERROR`, `404 PRODUCT_NOT_FOUND`,
`400 PRODUCT_INACTIVE`, `409 REVIEW_EXISTS`, `403 PURCHASE_REQUIRED`

### DELETE /api/v1/reviews/{id}

Удаление отзыва. Требует авторизации. Автор отзыва или admin.

**Response:** `204 No Content`

**Ошибки:** `404 REVIEW_NOT_FOUND`, `403 REVIEW_FORBIDDEN`

---

## Enum'ы

### OrderStatus

`CREATED` → `PAID` → `ASSEMBLING` → `DELIVERING` → `COMPLETED`
(или `CANCELLED` из `CREATED`/`PAID`)

### PaymentStatus

```
PENDING → AUTHORIZED → CAPTURED
                    ↘ FAILED
PENDING → CANCELLED
AUTHORIZED → REFUND_PENDING → REFUNDED
CAPTURED → REFUND_PENDING → REFUNDED
```

### PaymentMethod

`CARD`, `SBP`, `ON_DELIVERY`

### PaymentWebhookStatus

`CAPTURED`, `FAILED`

---

## Коды ошибок

| Код | HTTP | Описание |
| --- | --- | --- |
| `VALIDATION_ERROR` | 400 | Нарушение валидации входных данных |
| `BAD_REQUEST` | 400 | Некорректный JSON или параметры |
| `INVALID_QUANTITY` | 400 | Количество ≤ 0 |
| `EMAIL_CHANGE_NOT_ALLOWED` | 400 | Попытка изменить email через профиль |
| `INVALID_UUID` | 400 | Некорректный UUID в пути |
| `PATH_PARAMETER_REQUIRED` | 400 | Отсутствует параметр пути |
| `INVALID_AVATAR_URL` | 400 | Некорректный URL аватара |
| `FILE_REQUIRED` | 400 | Файл не загружен |
| `INVALID_FILE_TYPE` | 415 | Файл не является изображением |
| `FILE_TOO_LARGE` | 413 | Файл превышает 5 МБ |
| `UNAUTHORIZED` | 401 | Отсутствует или некорректный токен |
| `INVALID_TOKEN` | 401 | Неверный или истёкший токен |
| `TOKEN_EXPIRED` | 401 | Срок действия токена истёк |
| `INVALID_CREDENTIALS` | 401 | Неверный email/пароль |
| `INVALID_REFRESH_TOKEN` | 401 | Неверный refresh-токен |
| `REFRESH_TOKEN_EXPIRED` | 401 | Срок действия refresh-токена истёк |
| `INVALID_PIN` | 401 | Неверный PIN (с `details.attemptsLeft`) |
| `INVALID_SIGNATURE` | 401 | Неверная подпись вебхука |
| `FORBIDDEN` | 403 | Требуется роль admin |
| `ORDER_FORBIDDEN` | 403 | Заказ принадлежит другому пользователю |
| `REVIEW_FORBIDDEN` | 403 | Отзыв принадлежит другому пользователю |
| `PURCHASE_REQUIRED` | 403 | Нет завершённого заказа для отзыва |
| `ACCOUNT_LOCKED` | 423 | Аккаунт заблокирован в Keycloak |
| `PIN_LOCKED` | 423 | PIN заблокирован (с `details.lockedUntil`) |
| `RATE_LIMIT_EXCEEDED` | 429 | Превышен лимит запросов |
| `PRODUCT_NOT_FOUND` | 404 | Товар не найден |
| `CATEGORY_NOT_FOUND` | 404 | Категория не найдена |
| `ORDER_NOT_FOUND` | 404 | Заказ не найден |
| `ADDRESS_NOT_FOUND` | 404 | Адрес не найден |
| `PAYMENT_NOT_FOUND` | 404 | Платёж не найден |
| `REVIEW_NOT_FOUND` | 404 | Отзыв не найден |
| `CART_ITEM_NOT_FOUND` | 404 | Позиция корзины не найдена |
| `EMAIL_ALREADY_EXISTS` | 409 | Email уже зарегистрирован |
| `PIN_ALREADY_SET` | 409 | PIN уже установлен |
| `OUT_OF_STOCK` | 409 | Недостаточно остатков |
| `REVIEW_EXISTS` | 409 | Отзыв уже существует |
| `CANCEL_NOT_ALLOWED` | 409 | Заказ нельзя отменить |
| `INVALID_STATUS_TRANSITION` | 409 | Недопустимый переход статуса |
| `INVALID_PAYMENT_STATUS` | 409 | Недопустимый статус платежа |
| `ALREADY_PROCESSED` | 409 | Вебхук уже обработан |
| `ADDRESS_IN_USE` | 409 | Адрес используется в активном заказе |
| `CART_IS_EMPTY` | 400 | Корзина пуста |
| `PRODUCT_INACTIVE` | 400 | Товар неактивен |
| `KEYCLOAK_NOT_CONFIGURED` | 502 | Keycloak не настроен |
| `KEYCLOAK_ERROR` | 502 | Ошибка вызова Keycloak API |
| `TOKEN_EXCHANGE_FORBIDDEN` | 403 | Token exchange запрещён для admin |
| `WEBHOOK_NOT_CONFIGURED` | 500 | Не задан `PAYMENT_WEBHOOK_SECRET` |
| `INTERNAL_ERROR` | 500 | Внутренняя ошибка сервера |
| `DB_ERROR` | 500 | Ошибка базы данных |
