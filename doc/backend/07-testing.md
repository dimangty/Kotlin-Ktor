# Тестирование

## Обзор

Тесты — в `backend/src/test/kotlin/com/example/kursovikkmp/backend/`.
Используется `kotlin-test` + `ktor-server-test-host` (in-memory тестовый сервер).
Основная БД для тестов — **H2 in-memory** (режим PostgreSQL). Для smoke-тестов
на реальном PostgreSQL — **Testcontainers**.

## Запуск тестов

```bash
# Все тесты (H2, быстро)
./gradlew :backend:test

# Только тесты без Docker (H2)
./gradlew :backend:test --tests "com.example.kursovikkmp.backend.ApplicationTest"

# С Testcontainers (требует Docker)
./gradlew :backend:test --tests "com.example.kursovikkmp.backend.PostgresIntegrationTest"
```

## Конфигурация тестов

В `@BeforeTest` тесты устанавливают system properties:

```kotlin
System.setProperty("shopkmp.auth.backend", "local")  // локальный режим без Keycloak
System.setProperty("shopkmp.test", "true")            // тестовый режим
```

В `@AfterTest` — очищают. Это обеспечивает:
- H2 in-memory вместо PostgreSQL
- Локальный HS256 вместо Keycloak JWT
- Rate limiter отключён по умолчанию (если не включён явно)
- `anyAdminExistsInDb()` возвращает false (для тестов бутстрапа admin)

## Тестовые файлы

### ApplicationTest.kt

Основные интеграционные тесты API через `testApplication`. Покрывает:

| Тест | Что проверяет |
| --- | --- |
| `publicCatalogEndpointsReturnSeededData` | Health, категории, популярные товары, изображения |
| `unknownProductImageReturns404` | 404 для несуществующего изображения |
| `userCanRegisterUsePinCreateOrderAndConfirmPayment` | Полный flow: регистрация → PIN → адрес → корзина → заказ → подтверждение платежа |
| `addingSameProductToCartTwiceSumsQuantity` | Суммирование количества при повторном добавлении |
| `cartIdempotencyKeyReplaysSameResult` | Идемпотентность корзины |
| `orderUsesDiscountPriceFromForUpdateSnapshot` | Цена со скидкой в заказе |
| `protectedEndpointsRejectMissingBearerTokenAndAdminRoutesCheckRole` | 401 без токена, 403 без admin |
| `registrationDuplicateEmailReturns409` | 409 при дублировании email |
| `webhookSignatureValidation` | HMAC-подпись вебхука, replay protection |
| `repeatedConfirmReturns409` | 409 при повторном подтверждении |
| `refundNonExistentPaymentReturns404` | 404 для несуществующего платежа |
| `refundPendingPaymentReturns409` | 409 при возврате PENDING-платежа |
| `webhookOnPendingPaymentReturns409` | 409 при вебхуке на PENDING-платеж |
| `webhookRetryAfterNonExistentPaymentSucceeds` | Retry вебхука после 404 (nonce удаляется) |
| `updateProfileRejectsInvalidPhone` | Валидация телефона E.164 |
| `avatarUploadReturnsWorkingUrl` | Загрузка аватара (multipart), раздача |
| `avatarUploadRejectsInvalidImageFormat` | 415 для не-изображения |
| `avatarUploadRejectsLargeFile` | 413 для файла > 5 МБ |
| `orderStatusTransitionAndReviewFlow` | Переход статусов + отзыв после COMPLETED |
| `passwordValidationRejectsWeakPasswords` | Валидация пароля (короткий, только буквы, только цифры, тривиальный) |
| `ratingIsNullWhenNoReviewsAndUpdatesOnDelete` | Рейтинг null без отзывов, пересчёт при удалении |
| `onDeliveryOrderReachesPaidOnConfirmAndCanBeCancelled` | ON_DELIVERY → CAPTURED → PAID → CANCELLED → REFUNDED |
| `avatarJsonUrlRejectsExternalUrl` | 400 для внешнего URL аватара |
| `avatarJsonUrlRejectsTraversal` | 400 для path traversal |
| `avatarJsonUrlRejectsJavascriptScheme` | 400 для `javascript:` |
| `avatarJsonUrlAcceptsRelativeUploads` | 200 для относительного `/uploads/...` |
| `secondCreateOrderReturnsCartIsEmpty` | 400 CART_IS_EMPTY при повторном заказе |
| `cartPreservesPriceSnapshot` | Сохранение снимка цены в корзине |

### PinLockoutTest.kt

Тесты блокировки PIN:

| Тест | Что проверяет |
| --- | --- |
| `invalidPinReturnsAttemptsLeft` | `details.attemptsLeft` в ответе |
| `pinLocksAfterMaxAttempts` | Блокировка после 5 попыток, `423 PIN_LOCKED` |
| `pinRemovedAfterMaxLockCount` | Удаление PIN после 3 блокировок |
| `lockedPinRejectsEvenCorrectPin` | Заблокированный PIN не принимает даже верный |

### ValidatePinTest.kt

Unit-тесты валидации PIN (`validatePin()`):

- Тривиальные PIN отклоняются (`1234`, `2345`, `4321`, ...)
- Все одинаковые цифры отклоняются (`1111`, `222222`)
- Повторяющиеся двухзначные паттерны (`1212`, `1010`)
- Повторяющиеся блоки (`123123`)
- Парные повторяющиеся (`1122`, `3344`)
- Восходящие/нисходящие последовательности (`1234`, `9876`)
- Корректные PIN принимаются (`4821`, `7290`, ...)

### AuthRateLimiterTest.kt

Тесты rate limiter:

| Тест | Что проверяет |
| --- | --- |
| `xffWithIpv6ReturnsIpv6` | X-Forwarded-For с IPv6 |
| Fallback при сбое Redis | In-memory fallback (не fail-open) |
| Rate limit срабатывает | 429 после превышения лимита |

### KeycloakAuthBackendSignatureTest.kt

Тесты JWT-верификации Keycloak:

- Проверка подписи RS256 через mock RSAKeyProvider
- Отклонение токена с неверной подписью
- Отклонение истёкшего токена
- Извлечение ролей из `realm_access` и `resource_access`

### OrderServiceTest.kt

Unit-тесты бизнес-логики заказов (без HTTP):

- Создание заказа с пустой корзиной → `CART_IS_EMPTY`
- Отмена заказа с возвратом остатков
- Переход статусов по конечному автомату
- Отмена недопустимого статуса → `CANCEL_NOT_ALLOWED`

### PaymentServiceTest.kt

Unit-тесты платежей:

- Подтверждение `CARD` → `AUTHORIZED`
- Подтверждение `ON_DELIVERY` → `CAPTURED` + заказ `PAID`
- Вебхук `CAPTURED` → заказ `PAID`
- Вебхук `FAILED` → `FAILED`
- Дедупликация вебхуков
- Возврат с вызовом шлюза

### CartServiceTest.kt

Unit-тесты корзины:

- Добавление с проверкой остатка
- Обновление количества
- Удаление позиции
- Очистка корзины
- Расчёт суммы только по доступным товарам

### PostgresIntegrationTest.kt

Smoke-тесты на реальном PostgreSQL через **Testcontainers**:

- Запускает `postgres:16-alpine` в Docker-контейнере
- Применяет Flyway-миграции
- Проверяет критический flow: регистрация → корзина → заказ → подтверждение → вебхук
- **Требует Docker** — если Docker недоступен, тесты пропускаются

```kotlin
companion object {
    private val dockerAvailable: Boolean = runCatching {
        DockerClientFactory.instance().client()
        true
    }.getOrDefault(false)

    private val postgres: PostgreSQLContainer<*>? = if (dockerAvailable) {
        PostgreSQLContainer("postgres:16-alpine")...
    } else null
}
```

## Зависимости для тестов

```kotlin
testImplementation(libs.kotlin.test)
testImplementation(libs.ktor.server.test.host)
testImplementation(libs.testcontainers.postgresql)
testImplementation(libs.testcontainers.junit.jupiter)
testImplementation("com.h2database:h2:2.3.232")
```

## Покрытие

Тесты покрывают:

- **Публичные эндпоинты:** health, категории, товары, поиск, отзывы (чтение)
- **Аутентификация:** регистрация, логин, refresh, logout, PIN (set/login/change/delete)
- **Авторизация:** 401 без токена, 403 без admin, проверка принадлежности ресурсов
- **Корзина:** CRUD, идемпотентность, проверка остатков, цена со скидкой
- **Заказы:** создание, список, детали, отмена, переход статусов
- **Платежи:** подтверждение, вебхук (HMAC, replay), возврат
- **Отзывы:** создание (с проверкой покупки), удаление, пересчёт рейтинга
- **Аватары:** multipart-загрузка, валидация формата/размера, path traversal
- **Валидация:** email, телефон (E.164), пароль, PIN
- **Rate limiting:** лимиты, fallback Redis → in-memory, X-Forwarded-For
- **Безопасность:** блокировка PIN, дедупликация вебхуков, идемпотентность

## Статический анализ

```bash
# detekt (статический анализатор Kotlin)
./gradlew :backend:detekt
```

detekt конфигурация — в проекте (плагин `io.gitlab.arturbosch.detekt`).
