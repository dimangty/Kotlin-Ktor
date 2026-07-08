# Code Review — ShopKMP

Ревью проекта `HomeWork/` относительно задания в корневом `README.md` (README не изменялся).

**Объём ревью:** backend (Ktor + Exposed + Flyway, `backend/`), клиент Compose Multiplatform (`core/`, `feature/`, `composeApp/`, `iosApp/`), инфраструктура (`Dockerfile`, `docker-compose.yml`, `docker/`), миграции и тесты.

**Общая оценка:** проект в хорошем состоянии и заметно превосходит типовой уровень MVP-курсовой: реальная проверка JWT (RS256, iss/aud/exp/nbf, JWKS-кэш), серверный PIN с Argon2 и блокировками, HMAC-подпись webhook с защитой от replay, Flyway-миграции с FK и unique-констрейнтами, шифрованное хранилище токенов на клиенте (EncryptedSharedPreferences / Keychain), задокументированные отклонения от контракта в `docs/api-deviations.md`, интеграционные тесты backend. Ниже — замечания, сгруппированные по критичности.

---

## High

### H1. Загрузка аватара возвращает нерабочий URL (файл невозможно получить)

**Где:** `backend/src/main/kotlin/com/example/kursovikkmp/backend/Routes.kt:130-133` и `saveAvatar` (`Routes.kt:408-415`), раздача — `Application.kt:112-127`.

**Проблема:** несогласованы три пути:
- `saveAvatar` пишет файл в `<UPLOADS_DIR>/<userId>/<file>` (без сегмента `users/`);
- клиенту возвращается URL `"/$uploadsDir/users/<userId>/<file>"`, где `$uploadsDir` — это **путь файловой системы контейнера** (`/var/uploads/shopkmp` из docker-compose), а не HTTP-префикс;
- маршрут раздачи — `GET /uploads/{path...}`, который резолвит путь относительно `UPLOADS_DIR`.

В результате в docker-окружении возвращается URL вида `//var/uploads/shopkmp/users/<id>/x.png` (утечка внутреннего пути + 404), а даже с дефолтным `UPLOADS_DIR=uploads` URL `/uploads/users/<id>/x.png` не совпадает с реальным расположением файла `/uploads/<id>/x.png`. Аватар после загрузки никогда не отобразится. Контракт README (`PUT /api/v1/users/me/avatar`) фактически сломан.

**Рекомендация:** возвращать URL относительно HTTP-маршрута, а не файловой системы: `"/uploads/users/${user.id}/$serverName"`, и в `saveAvatar` писать в `baseDir.resolve("users").resolve(userId)` (либо убрать `users/` в обоих местах). Добавить интеграционный тест: загрузить multipart-аватар → GET по возвращённому `avatarUrl` → 200.

### H2. Статусная машина платежей не проверяется (confirm / refund / webhook)

**Где:** `ShopStore.kt:805-853` (`confirmPayment`, `refundPayment`, `paymentWebhook`).

**Проблема:** README задаёт машину состояний `PENDING → AUTHORIZED → CAPTURED` (ветки `FAILED`, `REFUNDED`), но переходы никак не валидируются:
- `confirmPayment` безусловно ставит `AUTHORIZED` — повторный вызов «откатывает» уже `CAPTURED`/`REFUNDED` платёж обратно в `AUTHORIZED` и перезаписывает `transactionId`;
- `refundPayment` (admin) делает `UPDATE` без проверки существования и статуса: возврат для `PENDING`-платежа возможен, а для несуществующего id `update` затронет 0 строк и последующий `.single()` бросит `NoSuchElementException` → `500 INTERNAL_ERROR` вместо `404`;
- `paymentWebhook` может перевести `REFUNDED`/`CANCELLED` платёж в `CAPTURED` и заново пометить отменённый заказ как `PAID`.

**Рекомендация:** в каждом методе загружать платёж (с `forUpdate`), проверять допустимость перехода и отвечать `409` (`INVALID_PAYMENT_STATUS`) при недопустимом, `404` — при отсутствии. Минимальная матрица: `confirm: PENDING→AUTHORIZED`; `webhook: AUTHORIZED→CAPTURED|FAILED`; `refund: CAPTURED|AUTHORIZED→REFUNDED`. Покрыть тестами повторный confirm и refund несуществующего id.

### H3. Token exchange с `requested_subject` — компрометация client secret = компрометация всех аккаунтов

**Где:** `Auth.kt:143-153` (`tokenExchange`), `docker-compose.yml` (Keycloak `start-dev`, `--features=token-exchange`), `docker/keycloak/realm-export.json` (захардкоженный secret).

**Проблема:** вход по PIN реализован через legacy impersonation token exchange: сервисный клиент `shopkmp-backend` может выпустить токены **от имени любого пользователя**. Риск честно описан в `docs/api-deviations.md` (M8), но в самом `realm-export.json` ограничивающие fine-grained permissions не настроены, secret захардкожен и совпадает с дефолтом в `.env.example`, а Keycloak работает в `start-dev` без TLS. Это осознанный компромисс демо-стенда, но по сути — единая точка полной компрометации.

**Рекомендация:** раз README менять нельзя, довести до конца собственные мтитигации из api-deviations.md: (1) включить fine-grained admin permissions на token-exchange прямо в `realm-export.json`, а не только в инструкции; (2) генерировать secret при первом запуске (скрипт/entrypoint) вместо дефолта; (3) как альтернатива impersonation — хранить свой refresh-токен пользователя, полученный при первом входе, и обменивать его (без права выпускать токены для произвольного `sub`).

---

## Medium

### M1. Поиск реализован через SQL `LIKE`, а не OpenSearch — расхождение с README не задокументировано

**Где:** `ShopStore.kt:422-460` (`searchProducts`), README: «Полнотекстовый поиск через индекс OpenSearch», «туда же пишутся поисковые индексы».

**Проблема:** OpenSearch фактически используется только для логов; поисковых индексов нет, поиск — `LIKE '%q%'` по name/description (не масштабируется, нет ранжирования/морфологии). Само по себе для MVP приемлемо, но это отклонение от заявленной архитектуры, и в `docs/api-deviations.md` оно не отражено — при том, что документ позиционируется как «official deviations log».

**Рекомендация:** минимум — добавить пункт в `api-deviations.md` («search served from PostgreSQL LIKE; OpenSearch used for logs only»). Лучше — до полноценной интеграции OpenSearch перейти на PostgreSQL full-text search (`to_tsvector`/`websearch_to_tsquery` + GIN-индекс): одна миграция, честное ранжирование.

### M2. iOS-клиент не сможет обратиться к backend: ATS блокирует `http://127.0.0.1:8080`

**Где:** `core/network/src/iosMain/.../NetworkSettings.ios.kt` (`http://127.0.0.1:8080`), `iosApp/iosApp/Info.plist` — ключа `NSAppTransportSecurity` нет.

**Проблема:** App Transport Security по умолчанию запрещает cleartext HTTP, включая localhost. Все сетевые вызовы iOS-приложения упадут (`NSURLErrorDomain -1022`), т.е. сценарии MVP на iOS не работают. Для Android аналогичный вопрос решён корректно через `network_security_config.xml`.

**Рекомендация:** добавить в `Info.plist` `NSAppTransportSecurity → NSAllowsLocalNetworking = true` (узкое исключение только для локальной сети, без `NSAllowsArbitraryLoads`). Проверить сценарий логина на симуляторе.

### M3. Временные метки хранятся как VARCHAR со строковой сортировкой

**Где:** `Tables.kt` / `V1__create_tables.sql` (`created_at VARCHAR(64)`, `locked_until VARCHAR(64)` и т.д.), сортировки `orderBy(OrdersTable.createdAt)`, `orderBy(ProductsTable.createdAt)`, `orderBy(ReviewsTable.createdAt)`.

**Проблема:** `Instant.now().toString()` даёт переменную точность (`…T10:00:00Z` против `…T10:00:00.123Z`), и лексикографический порядок таких строк не совпадает с хронологическим ('Z' > '.'). Сортировка «новые сверху» и `sort=new` могут ошибаться на записях, совпадающих до секунды. Плюс теряются типизация, TZ-семантика и индексируемость; `lockedUntil` парсится `Instant.parse` в рантайме.

**Рекомендация:** миграция на `TIMESTAMPTZ` + `timestamp()`/kotlinx-datetime в Exposed; в DTO по-прежнему отдавать ISO-строку. Если менять схему поздно — минимум нормализовать запись: `Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()` с фиксированной точностью.

### M4. CORS: `anyHost()` по умолчанию при разрешённом заголовке Authorization

**Где:** `Application.kt:63-75`.

**Проблема:** если `ALLOWED_ORIGINS` не задан (а в `docker-compose.yml` он не задан), API отвечает CORS-разрешением любому origin. Для чисто мобильного клиента риск ограничен, но это дефолт-небезопасная конфигурация: любой сайт сможет дергать API из браузера жертвы, как только появится web-клиент или токен в cookie.

**Рекомендация:** инвертировать дефолт — без `ALLOWED_ORIGINS` не включать CORS вовсе (или разрешать только localhost-порты дев-стенда), а `anyHost()` оставить только за явным флагом `CORS_ALLOW_ALL=true`.

### M5. Регистрация через Keycloak: сбой финального логина оставляет «полусозданного» пользователя

**Где:** `ShopStore.kt:39-62` (`register`).

**Проблема:** порядок: создать пользователя в Keycloak → вставить в БД (с компенсацией при ошибке) → `kc.login(...)`. Компенсация покрывает только шаг вставки в БД. Если упадёт финальный `login` (парольная политика реалма, временная недоступность Keycloak), клиент получит ошибку регистрации, но пользователь уже создан в Keycloak и в БД: повторная попытка даст `409 EMAIL_ALREADY_EXISTS`, а пароль пользователь «не подтвердил» — тупик для клиентского сценария №1 из README.

**Рекомендация:** расширить компенсацию на весь блок (при исключении в `login` удалять пользователя и из Keycloak, и из БД), либо не выполнять login вовсе, а выпускать токены из ответа создания (admin-api + password grant в одном retry-цикле). Добавить тест с недоступным Keycloak (mock).

### M6. N+1-запросы в списочных методах

**Где:** `ShopStore.kt`: `listOrders` → `toOrderDto()` грузит items отдельным запросом на каждый заказ (`ShopStore.kt:1105-1114`); `getReviews` — запрос автора на каждый отзыв (`ShopStore.kt:864-875`); `buildCart` — запрос товара на каждую позицию (`ShopStore.kt:956-977`).

**Проблема:** страница в 20 заказов = 21 запрос; 20 отзывов = 21 запрос. Для батчевой загрузки товаров паттерн уже есть (`toProductRecords` с `inList`) — но применён не везде.

**Рекомендация:** повторить подход `toProductRecords`: собрать id страницы и грузить связанные строки одним `inList`-запросом (для заказов — `OrderItemsTable.orderId inList …` + `groupBy`; для отзывов — join c `UsersTable` или батч по `userId`).

---

## Low

### L1. Гонка при регистрации даёт 500 вместо 409

**Где:** `ShopStore.kt:33-38` — проверка email и вставка идут в разных транзакциях.

Postgres спасёт unique-констрейнт, но при одновременной регистрации одного email второй запрос получит `ExposedSQLException` → `500 INTERNAL_ERROR` вместо `409`. Заодно: в Exposed-описании `UsersTable` (H2-режим) `email` без `uniqueIndex` — тестовый контур мягче боевого.
**Рекомендация:** ловить нарушение unique-констрейнта и маппить в `409 EMAIL_ALREADY_EXISTS`; добавить `uniqueIndex` на `UsersTable.email` в `Tables.kt`.

### L2. Поиск: фильтр цены по базовой цене, сортировка — по эффективной

**Где:** `ShopStore.kt:446-451` (`price greaterEq/lessEq`), тогда как `listProducts` сортирует по `coalesce(discountPrice, price)`.

Товар за 3990 со скидкой 3490 не попадёт в фильтр `priceMax=3500`, хотя покупатель видит цену 3490.
**Рекомендация:** фильтровать по `coalesce(ProductsTable.discountPrice, ProductsTable.price)` — так же, как в сортировке.

### L3. `PUT /users/me` не валидирует телефон

**Где:** `ShopStore.kt:182-202` (`updateProfile`), при этом `register` требует E.164 (`validatePhone`).

Через редактирование профиля можно сохранить произвольную строку в `phone`.
**Рекомендация:** вызывать `validatePhone(request.phone)` (и, по аналогии, ограничить длину `fullName`).

### L4. Все товары отдают одну и ту же mock-картинку

**Где:** `Application.kt:109-111` — `GET /images/products/{name}` игнорирует `{name}` и всегда отдаёт один сгенерированный PNG.

Для демо приемлемо, но карточки каталога неразличимы, а несуществующее имя не даёт 404.
**Рекомендация:** как минимум варьировать цвет/подпись по `{name}` (children hash) и возвращать 404 для неизвестных имён, чтобы поведение соответствовало контракту «фото товара».

### L5. Docker-контейнер backend работает от root

**Где:** `Dockerfile` (финальный образ `eclipse-temurin:17-jre-alpine` без `USER`).

**Рекомендация:** добавить непривилегированного пользователя:
`RUN adduser -D -u 10001 app && chown -R app /app` + `USER app`; каталоги `/var/log/shopkmp`, `/var/uploads/shopkmp` создавать с правами этого пользователя.

### L6. Webhook-идемпотентность: nonce расходуется даже при ошибке обработки, хранилище — in-memory

**Где:** `Routes.kt:351-406`.

`webhookId` добавляется в set до вызова `store.paymentWebhook`; если платёж не найден (404), ретрай шлюза с тем же id получит `409 ALREADY_PROCESSED`. При переполнении (>10k) set очищается целиком — окно для replay; после рестарта защита обнуляется (timestamp-окно в 300 c это частично компенсирует).
**Рекомендация:** регистрировать nonce после успешной обработки (или откатывать при исключении); чистить по возрасту записи, а не `clear()`; при переходе к нескольким инстансам — вынести дедупликацию в БД (unique-таблица `processed_webhooks`).

### L7. Инфраструктурные порты и отключённая безопасность OpenSearch торчат наружу

**Где:** `docker-compose.yml` — `5432`, `9200`, `9600`, `5601` проброшены на хост, `DISABLE_SECURITY_PLUGIN: true`.

Для локального стенда нормально, но одна команда `docker compose up` на общедоступной машине открывает БД и логи всем.
**Рекомендация:** привязать порты к loopback (`127.0.0.1:5432:5432` и т.д.) — поведение для локальной разработки не изменится.

### L8. Локализация и покрытие клиента тестами

**Где:** например, `BackendSession.kt:72` — строка `"Текущее устройство"` захардкожена в `core/network`; тесты клиента — только `InMemoryShopRepositoryTest`.

UI-строка в сетевом модуле обходит имеющийся `StringsService`; ViewModel-логика (PIN-сценарии, refresh, корзина) не покрыта юнит-тестами, хотя MVVM-архитектура это позволяет.
**Рекомендация:** перенести строку в ресурсы/StringsService; добавить тесты на `RequestExecutor.refreshTokens()` (гонка 401), `PinViewModel` и маппинг ошибок `AuthServiceImpl`.

---

## Что сделано хорошо

- **Соответствие контракту README** систематически выдержано (auth/PIN/каталог/корзина/заказы/адреса/платежи/отзывы, формат ошибок с `traceId`, пагинация), а осознанные отклонения честно ведутся в `docs/api-deviations.md`.
- **Безопасность выше ожиданий MVP:** полная верификация RS256 JWT с JWKS-кэшем и pin'ом алгоритма; Argon2id для PIN, PBKDF2 для локального режима, `MessageDigest.isEqual` против timing-атак; anti-oracle коды ошибок PIN; HMAC-webhook с timestamp+nonce; защита от path traversal в `/uploads`; лимиты и валидация multipart.
- **Клиент:** шифрованное хранение токенов (EncryptedSharedPreferences / Keychain), сериализованный refresh через Mutex, типизированные ошибки (`attemptsLeft`, `lockedUntil`), cleartext только для эмуляторных хостов на Android.
- **Инфраструктура:** полный контур README поднимаятся одной командой (Postgres×2, Keycloak с импортом реалма, OpenSearch, Dashboards, Fluent Bit), healthchecks и зависимость порядка старта, multi-stage Dockerfile без Android SDK, fail-fast Flyway.
- **Данные:** миграции с FK, CHECK и unique-констрейнтами; `SELECT … FOR UPDATE` в критичных местах (PIN-login, склад, заказ); транзакционное создание заказа со снапшотом цен и возвратом склада при отмене.
