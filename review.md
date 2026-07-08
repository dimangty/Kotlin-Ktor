# Code Review — ShopKMP (HomeWork)

Ревью проекта относительно ТЗ в корневом `README.md` (ShopKMP: KMP-клиент iOS/Android + Ktor-backend + Keycloak + PostgreSQL + OpenSearch/Fluent Bit).

**Как проверялось:** прочитан весь backend, ключевые модули клиента (network, settings, auth, main, репозитории), миграции, docker-инфраструктура; выполнены сборки и тесты:

| Проверка | Результат |
| --- | --- |
| `:backend:test` (H2, local-auth) | ✅ проходит |
| `:composeApp:assembleDebug` (Android) | ❌ **не компилируется** |
| `:core:network:compileKotlinIosArm64` (iOS) | ❌ **не компилируется** |

**Общий вывод.** Объём и глубина проработки впечатляют: покрыты почти все endpoint'ы из ТЗ, серверный PIN с Argon2, блокировками и отзывом устройств, Keycloak-интеграция с JWKS, Flyway-миграции, полный конвейер логов Fluent Bit → OpenSearch, secure storage на клиенте (Keychain / EncryptedSharedPreferences). Но в текущем состоянии **мобильный клиент не собирается ни под Android, ни под iOS**, а backend в docker-окружении **не запустится против реального PostgreSQL** (Flyway). Это блокеры, которые перечёркивают демонстрацию остальной работы, — их нужно чинить в первую очередь.

---

## 🔴 High

### H1. Клиент не компилируется (Android и iOS): `kotlinx.datetime.Clock` не существует в datetime 0.7.x
`core/network/src/commonMain/.../api/request/RequestExecutor.kt:176`

```kotlin
private fun currentTimeMs(): Long = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
```

В `kotlinx-datetime 0.7.1` (указана в `gradle/libs.versions.toml`) `Clock`/`Instant` перенесены в `kotlin.time`. Сборка падает с `Unresolved reference 'System'` — проверено, падают и `assembleDebug`, и iOS-таргет. Судя по истории коммитов, это внесено последним фиксом ревью (M11, cooldown refresh) и не проверено сборкой.

**Рекомендация:** заменить на `kotlin.time.Clock.System.now().toEpochMilliseconds()` с `@OptIn(ExperimentalTime::class)` — или, поскольку значение используется только для измерения интервала (cooldown), лучше `TimeSource.Monotonic.markNow()` + `elapsedNow()`: монотонное время не прыгает при переводе часов. После фикса прогнать `./gradlew :composeApp:assembleDebug` и iOS-таргет; добавить обе сборки в CI/pre-commit, чтобы «фикс ревью» больше не ломал компиляцию незаметно.

### H2. iOS дополнительно ломает JVM-only API в commonMain
`core/network/src/commonMain/.../BackendSession.kt:92`

```kotlin
val hex = bytes.joinToString("") { "%02x".format(it) }
```

`String.format` есть только на JVM — под iOS `Unresolved reference 'format'` (проверено компиляцией). Т.е. iOS-таргет не собирался как минимум с момента добавления `randomUuid()`. ТЗ заявляет кроссплатформенность как ключевое свойство продукта.

**Рекомендация:** самый чистый вариант — вообще убрать самописный `randomUuid()` и объявить `expect fun randomUuid(): String` с actual-реализациями `java.util.UUID.randomUUID().toString()` (Android) и `NSUUID().UUIDString.lowercase()` (iOS): это заодно закрывает M7 (криптостойкость). Если оставлять common-код — заменить `format` на `(byte.toInt() and 0xFF).toString(16).padStart(2, '0')` или `@OptIn(ExperimentalStdlibApi::class) bytes.toHexString()`.

### H3. Backend не стартует против реального PostgreSQL: нет `flyway-database-postgresql`
`backend/build.gradle.kts:37`, `gradle/libs.versions.toml` (flyway = 11.15.0)

Начиная с Flyway 10 поддержка PostgreSQL вынесена в отдельный артефакт `org.flywaydb:flyway-database-postgresql`. Подключён только `flyway-core`, поэтому `migrate()` упадёт с «Unsupported Database: PostgreSQL», а `DatabaseFactory.init()` сделан fail-fast → контейнер `app` из `docker-compose.yml` уйдёт в crash-loop. Тесты этого не ловят: они работают на H2-fallback в обход Flyway.

**Рекомендация:** добавить в каталог версий и в `backend/build.gradle.kts` зависимость `org.flywaydb:flyway-database-postgresql` (той же версии, что `flyway-core`, — 11.15.0). После этого обязательно проверить полный стек руками: `docker compose up --build` → дождаться healthy → `curl localhost:8080/health` и один сценарий register/login. Чтобы класс проблем «работает на H2, падает на Postgres» не возвращался, завести интеграционный тест с Testcontainers-PostgreSQL (он же заявлен в ТЗ), который прогоняет Flyway-миграции на настоящем Postgres.

### H4. Миграция V4 — невалидный синтаксис PostgreSQL
`backend/src/main/resources/db/migration/V4__order_number_unique.sql`

```sql
ALTER TABLE orders ADD CONSTRAINT IF NOT EXISTS orders_number_unique UNIQUE (number);
```

PostgreSQL не поддерживает `ADD CONSTRAINT IF NOT EXISTS` — миграция упадёт синтаксической ошибкой (даже после фикса H3). Она к тому же избыточна: в `V1__create_tables.sql` колонка `number` уже объявлена `UNIQUE`.

**Рекомендация:** пока проект нигде не развёрнут — просто удалить `V4__order_number_unique.sql` (ограничение уже есть в V1). Если хочется оставить миграцию как идемпотентную страховку — заменить тело на `CREATE UNIQUE INDEX IF NOT EXISTS orders_number_unique ON orders (number);` (для индексов `IF NOT EXISTS` поддерживается). На будущее: каждую новую миграцию прогонять против реального Postgres (см. рекомендацию H3 про Testcontainers) — H2 в режиме совместимости такие ошибки не ловит.

### H5. Глобальный `synchronized` на весь backend
`backend/.../ShopStore.kt:898` — `private fun <T> locked(block: () -> T): T = synchronized(this) { block() }`

Каждый метод API обёрнут в один общий монитор. Под ним выполняются в том числе **блокирующие HTTP-вызовы в Keycloak** (`java.net.http.HttpClient.send` в `Auth.kt`) и **Argon2-хэширование** (сотни мс по дизайну). Итог: весь сервис обрабатывает строго один запрос за раз, а зависший Keycloak останавливает вообще всё (включая публичный каталог); плюс блокировка короутинных потоков Netty.

**Рекомендация:** удалить `locked { }` целиком — консистентность должны обеспечивать транзакции БД, а не мониторы JVM. Конкретно: (1) читающие методы уже атомарны внутри `transaction {}`; (2) для мест «прочитал → проверил → записал» (остатки, PIN-попытки, номер заказа) перенести инвариант в SQL — `UPDATE ... WHERE stock >= ?` с проверкой числа затронутых строк, unique-индексы уже есть (см. M3); (3) все блокирующие вызовы (Keycloak `HttpClient.send`, Argon2, `transaction {}`) обернуть в `withContext(Dispatchers.IO)` либо использовать `suspend`-клиент (Ktor client уже в проекте). Побочный бонус: уйдёт и риск дедлока «лок держится, пока ждём Keycloak, который ждёт нас».

### H6. Корзина необратимо ломается, если товар в ней деактивирован
`backend/.../ShopStore.kt:863-873` (`buildCart` → `activeProduct`), `ShopStore.kt:838-847`

`buildCart` вызывает `activeProduct`, который бросает `400 PRODUCT_INACTIVE`. Если товар сняли с продажи (`isActive = false`), пока он лежал в корзине, то падают **GET /cart, POST /cart/items, PATCH и DELETE /cart/items/{id}** (все они заканчиваются `buildCart`). Пользователь не может ни увидеть корзину, ни удалить проблемную позицию — только `DELETE /cart` целиком. По ТЗ `400` полагается только при *добавлении* неактивного товара.

**Рекомендация:** в `buildCart` не использовать `activeProduct`, а читать товар напрямую (`ProductsTable.selectAll().where { id eq ... }`) и для неактивных/удалённых позиций либо (а) молча исключать их из корзины (и из `totalAmount`), либо — лучше для UX — (б) возвращать позицию с флагом `isAvailable = false`, чтобы клиент показал «товар недоступен» и дал удалить её вручную. Проверку `activeProduct` оставить только в `addCartItem`/`updateCartItem` при увеличении количества и в `createOrder`. Добавить тест: положить товар в корзину → `isActive = false` → `GET /cart` возвращает 200.

---

## 🟠 Medium

### M1. `GET /auth/session` не соответствует контракту из ТЗ
`backend/.../Routes.kt:28-31`, `core/network/.../auth/AuthApi.kt:27-28`

ТЗ: `{ "user": {...}, "device": { "pinEnabled": true }, "cartItemsCount": 2 }`. Реализация возвращает плоский `UserDto` без `pinEnabled` и `cartItemsCount`. Клиент из-за этого определяет наличие PIN **по локальному флагу** (`BackendSession.isPinConfigured`): если PIN отозвали с другого устройства (сценарий, прямо описанный в ТЗ), приложение всё равно откроет экран PIN и получит 404 с generic-ошибкой; счётчик корзины на старте тоже недоступен.

**Рекомендация:** привести ответ к контракту ТЗ — новый DTO `SessionResponse(user, device, cartItemsCount)`; `pinEnabled` считать по `DevicePinsTable` для `deviceId`, переданного клиентом query-параметром (`GET /auth/session?deviceId=...`), `cartItemsCount` — суммой `quantity` из `CartItemsTable`. На клиенте: в `restoreSession()` обновлять локальный флаг PIN из ответа, а в `PinViewModel` обрабатывать `404 PIN_NOT_SET` при `pin/login` как «PIN отозван» — чистить `backendSession.clearPin()` и уводить на экран входа по паролю, а не показывать generic-ошибку.

### M2. Пагинация и поиск выполняются в памяти, а не в БД
`backend/.../ShopStore.kt:351-399, 570-579, 767-786`

`listProducts`, `searchProducts`, `listOrders`, `getReviews` делают `selectAll()` всей таблицы, затем фильтруют/сортируют/страничат в Kotlin. При этом ТЗ заявляет полнотекстовый поиск через OpenSearch — фактически это `contains` по названию/описанию, а зависимость `opensearch-java` вовсе не подключена (OpenSearch в compose используется только для логов). Для ДЗ терпимо, но это прямое расхождение с заявленной архитектурой + O(N) на каждый запрос.

**Рекомендация:** минимум — перенести всё в SQL средствами Exposed: `where { ... }` для фильтров (`categoryId inList`, `price greaterEq/lessEq`, `name.lowerCase() like "%q%"` через `LOWER(...) LIKE`), `orderBy(...)` для сортировок и `.limit(size, offset = page * size)` для пагинации; `totalItems` брать отдельным `count()`. Для поиска на Postgres этого достаточно (`ILIKE` или `to_tsvector`). Максимум (соответствие ТЗ) — подключить `opensearch-java`, индексировать товары при изменении и ходить в OpenSearch из `searchProducts`; если это не в приоритете — честнее поправить формулировку в собственной документации, чем оставлять расхождение.

### M3. Генерация номера заказа `max+1` небезопасна вне глобального лока
`backend/.../ShopStore.kt:535`

`(OrdersTable.selectAll().maxOfOrNull { it[OrdersTable.number] } ?: 1041) + 1` — full scan и гонка при >1 инстансе или после удаления H5 (unique-индекс превратит гонку в 500). Аналогично проверка остатков в `createOrder` — «прочитал → проверил → обновил» без `WHERE stock >= quantity`. Сейчас всё держится только на глобальном локе.

**Рекомендация:** номер заказа — завести PostgreSQL sequence (`CREATE SEQUENCE order_number_seq START 1042;`) миграцией и брать `nextval('order_number_seq')` (в H2-fallback sequence тоже поддерживается). Остатки — заменить пары select+update на один атомарный запрос: `ProductsTable.update({ (id eq ...) and (stock greaterEq qty) }) { it[stock] = stock - qty }` и, если вернулось 0 строк, бросать `409 OUT_OF_STOCK` с откатом транзакции (при отмене заказа — симметричный `stock + qty`). Тогда транзакция + БД дают корректность при любом числе инстансов, и H5 можно удалять безопасно.

### M4. URL картинок недостижимы с Android-эмулятора и реальных устройств
`docker-compose.yml` (`PUBLIC_BASE_URL: http://127.0.0.1:8080`), `backend/.../ShopStore.kt:1058-1063`, `core/network/.../NetworkSettings.android.kt`

API-клиент Android ходит на `10.0.2.2:8080`, а сервер подставляет в `imageUrls` абсолютные ссылки на `127.0.0.1:8080` — с эмулятора это localhost самого эмулятора, картинки не загрузятся.

**Рекомендация:** предпочтительный вариант — сервер отдаёт относительные пути (`/images/products/headphones.jpg`), а клиент резолвит их против своего `NetworkSettings.baseUrl` при маппинге DTO → domain (одно место — `toDomain()` в `BackendShopRepository`). Альтернатива без изменения клиента — строить абсолютный URL из заголовка запроса: в Ktor `call.request.origin.scheme/host/port` вместо статичного `PUBLIC_BASE_URL`. Проверить на эмуляторе, что картинки реально грузятся, — это первое, что видно на демо.

### M5. Token exchange в Keycloak, скорее всего, не заработает
`backend/.../Auth.kt:146-156`, `docker-compose.yml` (`--features=token-exchange`), `docker/keycloak/realm-export.json`

`loginByPin` использует token exchange с `requested_subject` (impersonation) от сервисного аккаунта. В Keycloak 23 этот сценарий требует ещё и `admin-fine-grained-authz` (включён только `token-exchange`), а permissions в realm-export заданы на клиенте, но не на пользователях. Интеграционных тестов с реальным Keycloak нет (ТЗ заявляет Testcontainers c Keycloak) — самый рискованный участок системы не проверен ничем, локальный режим (`AUTH_BACKEND=local`) его полностью обходит.

**Рекомендация:** во-первых, проверить сценарий руками: `docker compose up` → register → set PIN → `POST /auth/pin/login` и посмотреть, что вернёт Keycloak. Если exchange не проходит — либо (а) добавить `--features=token-exchange,admin-fine-grained-authz` и настроить в realm-export permission «impersonate»/«token-exchange» для сервисного аккаунта `shopkmp-backend`, либо (б) уйти от impersonation вовсе: выдавать при PIN-входе **собственные** токены backend'а (подписанные его ключом) — PIN и так проверяется на сервере, Keycloak для этого потока не обязателен. Во-вторых, закрепить результат интеграционным тестом с Testcontainers-Keycloak (register → PIN → pin/login → доступ к защищённому endpoint), чтобы регрессии ловились автоматически.

### M6. Клиент маскирует все ошибки под «пустые данные»
`feature/home/home-data/.../BackendShopRepository.kt` (везде `is RemoteResult.Error -> emptyList() / null / false`)

Сетевые ошибки, 401 после неудачного refresh, `OUT_OF_STOCK` при checkout — всё превращается в пустой каталог/корзину или молчаливый `null`. Пользователь не отличит «корзина пуста» от «нет сети», а детальные ошибки сервера (`attemptsLeft`, `items` в OUT_OF_STOCK), которые backend старательно отдаёт, на экранах каталога/корзины теряются (в PIN-флоу — обработано хорошо). `getCartItems` дополнительно делает N+1 (`getProduct` на каждую позицию) и выбрасывает серверные `priceSnapshot`/`totalAmount`.

**Рекомендация:** поменять сигнатуры `ShopRepository` с `List<T>` / `Boolean` / `T?` на `Result<T>` (или прокинуть уже существующий `RemoteResult` до domain-слоя) и во ViewModel'ях показывать `EpsFullscreenError` / toast — вся UI-инфраструктура для этого в проекте уже есть (`LceStateManager`, `FullScreenErrorType`). Для checkout отдельно маппить `errorCode == "OUT_OF_STOCK"` в понятное сообщение со списком позиций из `details`. `getCartItems` переписать на данные из `CartDto` без дозапросов: `productName`, `priceSnapshot`, `imageUrl` там уже есть (N+1 исчезает, суммы становятся серверными; `ShopCartItem.serverTotalRub` уже заготовлен под это).

### M7. `randomUuid()` — не криптостойкий, вопреки комментарию
`core/network/.../BackendSession.kt:85-94`

Комментарий утверждает «на JVM/Native это SecureRandom-backed», но `kotlin.random.Random.Default` — обычный xorshift, seeded временем. `deviceId` — фактически второй фактор PIN-входа (`POST /auth/pin/login` не требует токена): предсказуемый deviceId ослабляет схему.

**Рекомендация:** заменить на expect/actual: `java.util.UUID.randomUUID().toString()` на Android (CSPRNG) и `NSUUID().UUIDString.lowercase()` на iOS — заодно решается H2, а самописные `randomUuid()`/`isUuid()` и неверный комментарий удаляются. Существующая логика миграции в `BackendSession.deviceId` (перегенерация не-UUID значений) при этом продолжит работать; уже выданные слабые UUID перегенерировать не получится без сброса PIN — можно принять как известное ограничение и упомянуть в доке.

### M8. Ручная верификация JWT вместо подключённого `ktor-server-auth-jwt`
`backend/.../Auth.kt:280-351`

В зависимостях объявлены `ktor-server-auth-jwt` и `jwks-rsa` (и ТЗ описывает именно `install(Authentication)+JWKS`), но проверка написана вручную: парсинг заголовка, RS256, JWKS-кэш. Не проверяются `nbf`/`iat`, aud-проверка пропускается при пустом `aud`, любые ошибки формата дают исключения, конвертируемые в 401/500. Работает, но это ровно тот код, который не стоит писать самому, — и расхождение с заявленной архитектурой.

**Рекомендация:** заменить самописный `verifyJwt`/`fetchJwks` на штатный механизм из ТЗ: `install(Authentication) { jwt("keycloak-jwt") { verifier(JwkProviderBuilder(...).cached(...).build(), issuer) { withAudience(clientId) } validate { JWTPrincipal(it.payload) } } }` и обернуть защищённые маршруты в `authenticate("keycloak-jwt")`, а `requireUser` свести к чтению `JWTPrincipal` (роли — из `realm_access`). Библиотека сама проверяет подпись, `exp`/`nbf`, алгоритм и кэширует JWKS. Локальный режим (`AUTH_BACKEND=local`) оформить вторым authentication-провайдером, чтобы маршруты не знали о различии. Удалится ~120 строк самого чувствительного кода.

### M9. Загрузка аватара не реализована по сути
`backend/.../Routes.kt:89-104`

Multipart-ветка читает и **выбрасывает** файл, сохраняя фиктивный путь `/uploads/users/{id}/{fileName}` — GET по нему ничего не отдаст. Лимит ≤5 МБ из ТЗ не проверяется. На клиенте загрузки фото нет вовсе (в `ProfileApi` нет avatar-метода, экран «Изменить фото» из ТЗ отсутствует).

**Рекомендация:** на сервере — сохранять байты из `PartData.FileItem` в каталог из env (`UPLOADS_DIR`, в compose — volume), валидировать content-type (jpeg/png) и размер ≤ 5 МБ (читать поток порциями, обрывать при превышении с `400`), имя файла генерировать самим (`{userId}.jpg`), а не доверять `originalFileName`; добавить `GET /uploads/...` через `staticFiles`. На клиенте — метод в `ProfileApi` с multipart (`MultiPartFormDataContent`) и кнопку «Изменить фото» на экране редактирования профиля. Если фича не в приоритете для ДЗ — минимум: убрать фиктивный путь (возвращать `501` или не менять `avatarUrl`), чтобы API не врал.

### M10. Расхождения по заявленному стеку backend
ТЗ (`README.md`, раздел «Технологический стек»): Ktor 3.5 / JDK 21 / Koin / OpenAPI+Swagger UI / Testcontainers (PostgreSQL, Keycloak, OpenSearch) / logstash-logback-encoder. Фактически: Ktor **3.4.1**, JVM **17**, DI на backend нет (клиентский Koin есть), OpenAPI-генерации нет, Testcontainers нет, JSON-логи — самописный `AccessLog` (работает, но это не заявленный стек). Структура пакетов (`plugins/`, `auth/`, `users/`…) из ТЗ тоже не соблюдена — всё в 7 файлах одного пакета; `docker/backend/Dockerfile` из ТЗ отсутствует (его роль выполняет корневой `Dockerfile` — это ок, но текст ТЗ описывает другое).

**Рекомендация:** закрыть дешёвые пункты реально, дорогие — честно задокументировать. Дёшево: поднять `ktor = 3.5.x` в каталоге версий; `jvmTarget/JDK 21` (`eclipse-temurin:21-jre-alpine` в Dockerfile — образ уже есть в реестре); разнести `ShopStore`/`Routes` по пакетам `auth/`, `catalog/`, `cart/`, `orders/`, `payments/`, `reviews/`, `plugins/` — это чистый рефакторинг, заодно распадётся 1000-строчный `ShopStore`. Средне: Koin на backend (модуль с `TokenService`, `KeycloakAuthBackend`, сервисами) и logstash-logback-encoder вместо самописного `AccessLog`. Дороже: OpenAPI (Ktor Gradle-плагин из ТЗ) и Testcontainers (см. H3/M5). Что решено не делать — явно перечислить в README1/локальной документации как осознанные отступления.

### M11. Деньги на клиенте — `Double`
`feature/home/home-data/.../BackendShopRepository.kt:272-273`, `home-domain/.../ShopModels.kt`

Сервер аккуратно гоняет `BigDecimal` строками, клиент конвертирует в `Double` (`toRubDouble`) и считает суммы в плавающей точке. Для цен/итогов лучше `Long` в копейках или строка с сервера as-is (серверный `totalAmount` уже есть — `getCartTotal`, но список позиций считается по Double).

**Рекомендация:** в domain-моделях клиента хранить цену как `Long` в копейках (`priceKopecks`) с конвертацией из серверной строки в одном месте (`"4990.50" → 499050`, парсинг по точке без float), форматирование в рубли — только на уровне UI-маппинга. Суммы корзины/заказа вообще не считать на клиенте — брать серверные `totalAmount`/`priceSnapshot` (после фикса M6 они уже будут в `ShopCartItem`). Тогда `toRubDouble()` удаляется целиком.

---

## 🟡 Low

- **L1. Timestamp'ы в БД — VARCHAR.** `Tables.kt` / `V1` хранят `created_at`, `locked_until` строками. `V3` заполняет `created_at` PostgreSQL-форматом (`2026-07-08 12:34:56`), а код пишет `Instant.toString()` (`2026-07-08T12:34:56Z`) — лексикографическая сортировка «new» на смешанных форматах даёт неверный порядок.
  *Рекомендация:* миграцией сменить тип на `TIMESTAMPTZ` (`ALTER TABLE ... ALTER COLUMN created_at TYPE timestamptz USING created_at::timestamptz` — оба формата кастятся), в Exposed — `timestamp("created_at")` из `exposed-java-time`/`exposed-kotlin-datetime`; сравнения `lockedUntil` делать по `Instant`, а не по строке. Если менять тип не хочется — минимум привести V3 к ISO-формату (`to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SS"Z"')`).
- **L2. `TokenService` (local-режим) держит токены в памяти** — рестарт сервера разлогинивает всех.
  *Рекомендация:* для демо приемлемо — задокументировать ограничение рядом с описанием `AUTH_BACKEND=local`. Если захочется устойчивости — подписывать собственные JWT (HMAC-секрет из env) вместо словаря в памяти: код станет проще, а состояние исчезнет.
- **L3. CORS `anyHost()`** — помечено комментарием как демо-допущение.
  *Рекомендация:* читать список origin'ов из env (`ALLOWED_ORIGINS`, через запятую) и вызывать `allowHost()` по нему; `anyHost()` оставить только при `APP_ENV=local` — по аналогии с уже сделанной проверкой webhook-секрета.
- **L4. Жёстко зашитые русские строки в ViewModel'ях** (`PinViewModel`: «Пропустить», «Неверный PIN…», `BackendSession`: «Текущее устройство») при том, что в проекте есть `StringsService` и compose-resources (`Res.string.invalid_pin` используется рядом).
  *Рекомендация:* вынести все пользовательские строки в compose-resources (`strings.xml`) и получать через уже существующий `getString(Res.string...)`; в `BackendSession` (core-модуль без ресурсов) хранить не текст, а ключ/enum, и локализовать на уровне UI.
- **L5. `PinLocked` показывает время как substring UTC-строки** (`lockedUntil.substringAfter('T').take(8)`) — у пользователя из UTC+7 время будет «неправильное».
  *Рекомендация:* парсить `Instant.parse(lockedUntil)` и конвертировать в `TimeZone.currentSystemDefault()` через kotlinx-datetime (уже в зависимостях), либо показывать относительное время («через 5 минут») — для 5-минутной блокировки это даже понятнее.
- **L6. Пагинация на клиенте не используется** — всегда первая страница (20 товаров/заказов), бесконечной прокрутки нет, хотя backend её поддерживает.
  *Рекомендация:* прокинуть `page`/`size` в `ShopApi.getProducts/getOrders` и `ShopRepository`, во ViewModel'ях каталога и истории заказов подгружать следующую страницу по достижении конца списка (`LazyColumn` + индекс последнего видимого элемента), ориентируясь на `totalPages` из `PageResponse`. Либо осознанно зафиксировать «первые 20» как ограничение MVP в документации.
- **L7. Отзывы реализованы на сервере, но не в UI** — на карточке товара `reviews = 0` захардкожено; счётчика отзывов в API списка нет.
  *Рекомендация:* минимум — добавить `reviewsCount` в `ProductDto`/`ProductSummaryDto` (серверу это один `count()`) и показывать честное число вместо нуля. Полный вариант — секция отзывов на карточке товара: `GET /products/{id}/reviews` + форма создания (сценарий `PURCHASE_REQUIRED`/`REVIEW_EXISTS` сервер уже поддерживает и тестирует).
- **L8. `POST /users/me/change-password` не отзывает активные сессии/refresh-токены** после смены пароля.
  *Рекомендация:* в local-режиме — вызвать `sessions.logout(userId, null)` после смены пароля (метод уже есть); в Keycloak-режиме — POST на Admin API `/admin/realms/{realm}/users/{id}/logout` после `reset-password`. Клиент после смены пароля должен получить новую пару токенов или уйти на экран входа.
- **L9. H2 включён в production-зависимости** (`implementation("com.h2database:h2")`).
  *Рекомендация:* перевести в `runtimeOnly` под флагом или оставить только `testImplementation`, а H2-fallback в `DatabaseFactory` активировать лишь при явном `DB=h2` (сейчас он маскирует отсутствие конфигурации БД — ровно так и спрятались H3/H4).
- **L10. Мелочи:** пустой каталог `docker/app/`; устаревший дубликат `README1.md` (в git — удалённый `README.md`); `AccessLog` — busy-wait c `Thread.sleep(100)` и неограниченная очередь; в `ApplicationTest` JUnit4 `@org.junit.Before` вперемешку с kotlin.test (в `PinLockoutTest` — правильно `@BeforeTest`); warning'и компиляции (`KeychainSettings` без `@OptIn`, shadowed extension в `RemoteResult`).
  *Рекомендация:* удалить `docker/app/` и `README1.md` (история и так в git); `AccessLog` перевести на `LinkedBlockingQueue` с ограничением (например, 10 000) и `poll(timeout)` вместо sleep-цикла — или просто заменить на logstash-logback-encoder (см. M10, тогда класс удаляется); в `ApplicationTest` заменить `@org.junit.Before/After` на `@BeforeTest/@AfterTest`; warning'и закрыть `@OptIn(ExperimentalSettingsImplementation::class)` и переименованием/удалением затенённого extension в `RemoteResult`.
- **L11. `AuthServiceImpl.getPinDevices` при ошибке сети возвращает фиктивный локальный список устройств** — экран «Мои устройства» покажет данные, не подтверждённые сервером, включая уже отозванные PIN.
  *Рекомендация:* убрать `localPinDevices()`-fallback: при ошибке возвращать ошибку (после M6 сигнатуры это позволят) и показывать на экране состояние «не удалось загрузить» с кнопкой повтора — список источников доверия для security-экрана должен быть один: сервер.

---

## Что сделано хорошо

- **Покрытие ТЗ по API почти полное:** все сущности и endpoint'ы (auth, PIN c устройствами, каталог с подкатегориями, корзина, заказы с отменой и возвратом остатков, адреса, платежи с webhook и HMAC-подписью, отзывы с PURCHASE_REQUIRED) — включая коды ошибок из ТЗ (`EMAIL_ALREADY_EXISTS`, `PIN_ALREADY_SET`, `OUT_OF_STOCK`, `CANCEL_NOT_ALLOWED`, `ADDRESS_IN_USE`, `REVIEW_EXISTS`…).
- **PIN-механика по ТЗ реализована целиком:** Argon2id (password4j), 5 попыток → блокировка на 5 минут, 3 блокировки → удаление PIN, `attemptsLeft`/`lockedUntil` в ответах, отзыв PIN с другого устройства — и на это есть отдельные тесты (`PinLockoutTest`).
- **Секьюрити-детали выше среднего для ДЗ:** constant-time сравнение хэшей и webhook-подписей (`MessageDigest.isEqual`), запрет тривиальных PIN, обязательный webhook-секрет вне local-окружения, admin-роль из токена, а не из заголовка, PBKDF2 для local-паролей.
- **Клиентская архитектура** — честные Clean Architecture-слои (ui/domain/data × feature), MVVM с UiEvent/State, Koin, Navigation3, свой UI-kit; refresh-токены под мьютексом с повтором запроса после 401; secure storage (Keychain / EncryptedSharedPreferences) — ровно как в ТЗ.
- **Инфраструктура из ТЗ поднята полностью:** compose с healthcheck'ами и зависимостями, отдельный PostgreSQL для Keycloak, realm-export с двумя клиентами и ролями, Fluent Bit → OpenSearch с парсером JSON-логов, multi-stage Dockerfile с непривилегированным рантаймом.
- Backend-тесты покрывают happy-path сквозного сценария (регистрация → PIN → корзина → заказ → оплата), авторизацию и роль admin.

## Рекомендованный порядок исправлений

1. H1 + H2 — вернуть компилируемость клиента (и добавить в привычку `assembleDebug` + iOS-таргет перед коммитом; можно повесить на CI).
2. H3 + H4 — `flyway-database-postgresql` и починка/удаление V4, затем реально прогнать `docker compose up --build`.
3. H6 — неактивные товары в корзине.
4. H5 → M3 — убрать глобальный лок, перенеся инварианты в БД.
5. M1, M4 — контракт `/auth/session` и базовый URL картинок (это то, что сразу видно при демо на эмуляторе).
