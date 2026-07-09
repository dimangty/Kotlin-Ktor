# Code Review — ShopKMP (HomeWork)

Ревью проекта `HomeWork/` относительно ТЗ в корневом `README.md` (ShopKMP: KMP-клиент + Ktor-backend + инфраструктура Docker). README.md не изменялся.

**Общая оценка:** проект сильный. Реализованы все сущности и почти все эндпоинты контракта, PIN-логика с блокировками соответствует ТЗ, есть Flyway-миграции, HMAC-подпись вебхука с защитой от replay, Argon2id для PIN, защищённое хранение токенов на клиенте (Keychain / EncryptedSharedPreferences), лог-конвейер Fluent Bit → OpenSearch, а `docs/api-deviations.md` — профессиональная практика фиксации отклонений. Ниже — замечания по убыванию критичности.

---

## HIGH

### H1. Ошибки Keycloak превращаются в 502 вместо 401 — нарушение контракта аутентификации
`backend/.../Auth.kt` (`postForm`, ~строка 292): любой не-200 ответ Keycloak бросает `ApiException(BadGateway, "KEYCLOAK_ERROR")`. В результате в Keycloak-режиме:
- неверный пароль при `POST /auth/login` → `502 KEYCLOAK_ERROR` вместо `401 INVALID_CREDENTIALS` (контракт README);
- истёкший/отозванный refresh-токен при `POST /auth/refresh` → `502` вместо `401`;
- неверный старый пароль в `change-password` → `502` вместо `401`.

Это ломает и клиент: `RequestExecutor.refreshTokens()` очищает токены только при `401`, поэтому при протухшем refresh в Keycloak-режиме мёртвая сессия никогда не очищается, а пользователь видит «ошибку сервера» вместо «неверный пароль».

**Рекомендация:** в `postForm`/`tokenRequest` разбирать ответ Keycloak: статус 400/401 с `error=invalid_grant`/`invalid_client` маппить в `401 INVALID_CREDENTIALS` (login), `401 INVALID_REFRESH_TOKEN` (refresh), `423 ACCOUNT_LOCKED` для залоченного аккаунта; `502` оставить только для реальной недоступности Keycloak. Добавить тест на маппинг.

### H2. Загрузка аватара буферизует весь файл в память до проверки лимита — DoS-риск
`backend/.../Routes.kt:96-117`: проверка `Content-Length` необязательна (обходится chunked-запросом), после чего `part.streamProvider().readBytes()` читает **весь** файл в память и только потом сравнивает с 5 МБ. Запрос на несколько ГБ уложит JVM по памяти.

**Рекомендация:** читать поток порционно с жёстким лимитом (прервать чтение на 5 МБ + 1 байт и вернуть `413`), не полагаясь на `Content-Length`. Заодно проверять магические байты файла, а не только заявленный `Content-Type`.

### H3. Обещанный README артефакт `docker/backend/Dockerfile` отсутствует; JDK 17 вместо заявленного JDK 21
README («Инфраструктура запуска», «Сборка и запуск в Docker») обещает `docker/backend/Dockerfile` — мульти-стейдж с `shadowJar` и рантаймом `eclipse-temurin:21-jre-alpine`. В репозитории есть только корневой `Dockerfile` (installDist, `eclipse-temurin:17-jre-alpine`), каталог `docker/app/` пуст, а `backend/build.gradle.kts` собирает под `JVM_17`. README также заявляет «JDK 21 (LTS)». Поскольку README менять нельзя, это незакрытое расхождение с проверяемым артефактом ДЗ (в `docs/api-deviations.md` его нет — документ покрывает только API).

**Рекомендация:** либо добавить `docker/backend/Dockerfile` по описанию и поднять toolchain/рантайм до 21, либо явно зафиксировать отклонение в `docs/api-deviations.md` (раздел «Infrastructure»), объяснив выбор installDist vs shadowJar.

---

## MEDIUM

### M1. Ручная верификация JWT вместо заявленного `ktor-server-auth-jwt`
README (стек и пример кода) требует `Authentication(JWT)` + JWKS-verifier; зависимости `ktor-server-auth-jwt` и `jwks-rsa` подключены в `backend/build.gradle.kts`, но не используются — вместо этого в `Auth.kt` (~250 строк, `verifyJwt`/`publicKey`/`fetchJwks`) написана собственная проверка подписи/iss/aud/exp/nbf. Реализация неплохая, но самописная криптопроверка — типовой источник уязвимостей (нет clock leeway, `aud` фолбэк на `azp`, ручной парсинг).

**Рекомендация:** установить `Authentication { jwt("keycloak-jwt") { verifier(JwkProviderBuilder...) } }` как в README, обернуть маршруты в `authenticate {}` и удалить ручной код. Это уменьшит поверхность атаки и сблизит проект с ТЗ.

### M2. Общие DTO не вынесены в shared-модуль — дублирование контракта
README: «общие DTO-модели выносятся в shared-модуль KMP и сериализуются одним и тем же kotlinx.serialization». Фактически DTO продублированы: `backend/.../Models.kt` и `core/network/.../shop/ShopApiModel.kt`, `auth/AuthApiModel.kt` и т.д. Любое изменение контракта нужно синхронизировать вручную — расхождения обнаружатся только в рантайме.

**Рекомендация:** выделить модуль `:core:contract` (KMP, jvm+ios targets) с DTO и подключить его и в `:backend`, и в `:core:network`.

### M3. Заявленные элементы backend-стека отсутствуют
По таблице стека README не реализованы: **Koin** на backend (ручная передача `ShopStore` в роуты), **OpenAPI + Swagger UI** (генерация из кода), **Monitoring** (микрометрики; есть только `/health`), **logstash-logback-encoder** (вместо него самописный `AccessLog`), **Testcontainers** (тесты идут на H2 + локальном auth-режиме — путь Keycloak/PostgreSQL не покрыт ни одним тестом). Также Ktor **3.4.1** вместо заявленного **3.5** (`gradle/libs.versions.toml:13`).

**Рекомендация:** минимум — поднять Ktor до 3.5, включить OpenAPI-генерацию Gradle-плагином и добавить один Testcontainers-тест (PostgreSQL + Flyway), остальное зафиксировать в `api-deviations.md`.

### M4. Timestamps хранятся как VARCHAR — некорректная сортировка и невозможность range-запросов
`Tables.kt` / `V1__create_tables.sql`: `created_at VARCHAR(64)`. `Instant.toString()` даёт строки переменной длины (`...T12:00:00Z` vs `...T12:00:00.5Z`), и лексикографический `ORDER BY createdAt DESC` (история заказов, отзывы) упорядочивает такие значения неверно (`'.' < 'Z'`). Плюс нет индексов/диапазонных выборок по времени, а «популярное за 30 дней» реализуемо только денормализованным счётчиком.

**Рекомендация:** миграция на `TIMESTAMPTZ` (`timestamp()`/`timestampWithTimeZone` в Exposed), фиксированный формат на границе API.

### M5. Оформление заказа: цена читается без блокировки, резерв склада бессрочный
`ShopStore.createOrder()` (~строки 607-627): снапшот цены берётся через `activeProduct()` обычным select, а блокировка `forUpdate` и списание stock происходят вторым запросом — между ними цена/скидка может измениться (продадите по устаревшей цене). Кроме того, stock списывается при создании заказа, но неоплаченный заказ никогда не отменяется автоматически — товар «завис» в резерве навсегда.

**Рекомендация:** один `forUpdate`-select на товар для цены и остатка; фоновая задача (или проверка при чтении), отменяющая `CREATED`-заказы старше N минут с возвратом stock.

### M6. Клиент: очистка/сохранение токенов при refresh несогласованны
`core/network/.../RequestExecutor.kt`: при неуспехе refresh токены очищаются только на HTTP 401 (в связке с H1 — никогда в Keycloak-режиме), а в `getOrElse` любое не-IO исключение (например, `SerializationException` на неожиданном теле) **очищает** токены — пользователь разлогинивается из-за парсинга. Логика зеркально перевёрнута относительно желаемой.

**Рекомендация:** очищать сессию только на подтверждённый серверный отказ (`401`/`INVALID_REFRESH_TOKEN` после фикса H1); на сетевые, парсинговые и 5xx ошибки токены сохранять.

### M7. Тестов на клиенте практически нет, единственный тест проверяет неиспользуемый код
Backend покрыт хорошо (ApplicationTest — 16 сценариев, PinLockoutTest — 4). На клиенте единственный тест `InMemoryShopRepositoryTest`, при этом в DI забинден `BackendShopRepository` — тестируется мёртвый код. Логика PIN, refresh-mutex, маппинг ошибок (самое хрупкое) не покрыты.

**Рекомендация:** unit-тесты на `RequestExecutor` (retry после 401, mutex, cooldown), `PinViewModel` (режимы Create/Login/Change, attemptsLeft/lockedUntil), маппер ошибок. Неиспользуемые in-memory реализации удалить (см. L4).

### M8. Однонодовые in-memory механизмы: webhook-дедупликация и локальные токены
`Routes.kt`: `processedWebhookIds` — `ConcurrentHashMap` в памяти процесса; `TokenService` (локальный auth-режим) тоже. При рестарте контейнера защита от replay обнуляется (в пределах 5-минутного окна timestamp это смягчено), при 2+ репликах не работает вовсе.

**Рекомендация:** для демо допустимо — зафиксировать ограничение в `api-deviations.md`; при масштабировании — таблица `processed_webhooks` в PostgreSQL с TTL.

### M9. Риск имперсонации через token exchange — задокументирован, но не закрыт в realm-export
`docs/api-deviations.md` честно описывает M8-риск (клиент `shopkmp-backend` может выпускать токены за любого пользователя; утечка `KEYCLOAK_CLIENT_SECRET` = компрометация всех аккаунтов) и митигции, однако сами митигции (ограничение token-exchange policy) в `docker/keycloak/realm-export.json` не применены, секреты в нём захардкожены.

**Рекомендация:** внести ограничивающие policy прямо в realm-export; секрет клиента брать из переменной окружения при импорте, а не из файла в репозитории.

---

## LOW

### L1. `PaymentStatus.CANCELLED` расширяет enum контракта
README задаёт `PENDING → AUTHORIZED → CAPTURED`, ветки `FAILED`, `REFUNDED`; реализация добавляет `CANCELLED` (отмена неоплаченного заказа). Разумно, но в `api-deviations.md` не зафиксировано.
**Рекомендация:** добавить строку в deviations-док.

### L2. `changePin` не сбрасывает `lockCount`
`ShopStore.changePin()` сбрасывает `failedAttempts` и `lockedUntil`, но не `lockCount` — после двух блокировок и смены PIN первая же следующая блокировка удалит PIN.
**Рекомендация:** обнулять `lockCount` при успешной смене PIN (как при успешном входе).

### L3. Параллельное добавление одного товара в корзину может дать 500
`addCartItem`: select-then-insert без upsert; при гонке двух запросов уникальный индекс `cart_items_user_product_idx` даст `ExposedSQLException` → `500 INTERNAL_ERROR`.
**Рекомендация:** `INSERT ... ON CONFLICT DO UPDATE` (upsert в Exposed) либо перехват с повтором.

### L4. Мёртвый код: in-memory репозитории
`InMemoryProfileRepository` и `InMemoryShopRepository` не привязаны в DI (используются Backend-реализации).
**Рекомендация:** удалить или явно оставить как debug/preview-реализацию с комментарием.

### L5. Структура backend — один плоский пакет вместо заявленной модульной
README описывает `ru.shopkmp` с пакетами `plugins/`, `auth/`, `users/`, `catalog/`, `cart/`, `orders/`... Фактически всё лежит в `com.example.kursovikkmp.backend` (ShopStore.kt — 1278 строк, «god object» на все домены).
**Рекомендация:** разнести по фичевым пакетам, `ShopStore` разбить на `PinService`, `CartService`, `OrderService` и т.п. — это и путь к Koin из M3.

### L6. Несогласованная модульность клиента
`feature/auth` образцово разбит на `auth-ui`/`auth-domain`/`auth-data`, `feature/home` и `feature/profile` имеют domain/data, но **вся** их презентация (Home, Catalog, Cart, Orders, Profile, EditProfile, DeviceList, ProductDetails — 10+ экранов) лежит в `feature/main/.../container`.
**Рекомендация:** вынести экраны в соответствующие feature-модули; `main` оставить контейнером и навигацией.

### L7. `GET /uploads/{path...}` — публичный и читает файл целиком в память
Аватары доступны без авторизации любому, кто знает URL (UUID-имя — слабая, но защита), `Files.readAllBytes` для больших файлов неэкономен. Path-traversal при этом корректно закрыт (normalize + startsWith — хорошо).
**Рекомендация:** `call.respondFile`/стриминг; для приватности — отдача через авторизованный эндпоинт или подписанные URL (для демо можно оставить, зафиксировав решение).

### L8. Двойной README (README1.md) без указания канона
`README1.md` — отредактированная копия корневого README (обновлённые разделы про backend). Наличие двух почти идентичных документов по 640 строк создаёт риск расхождения и путает проверяющего.
**Рекомендация:** сократить README1.md до дельты: «что изменилось относительно корневого README + ссылка на docs/api-deviations.md».

### L9. Поиск LIKE '%q%' не масштабируется
Отклонение от OpenSearch-поиска задокументировано (хорошо), но `LIKE '%...%'` по `name`/`description` не использует индексы.
**Рекомендация:** как промежуточный шаг — расширение `pg_trgm` + GIN-индекс; целево — индексация товаров в уже поднятый OpenSearch.

---

## Что отмечено как сильные стороны

- Полное покрытие контракта эндпоинтов, включая PIN-девайсы, webhook, refund, отзывы с правилом «только после выполненного заказа».
- Безопасность выше среднего для учебного проекта: Argon2id с настроенными параметрами (`psw4j.properties`), HMAC-подпись вебхука с timestamp+nonce, constant-time сравнения (`MessageDigest.isEqual`), CORS default-deny, порты compose привязаны к `127.0.0.1`, `.env` в `.gitignore` + `.env.example`, fail-fast Flyway, `forUpdate`-блокировки в горячих местах.
- Клиент: Keychain/EncryptedSharedPreferences для токенов, mutex-сериализация refresh, восстановление сессии на splash по схеме из README.
- `docs/api-deviations.md` — правильный способ работать с незыблемым ТЗ; главная просьба — довести его до полноты (H3, M3, M8, L1).
