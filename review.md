# Code Review — ShopKMP (HomeWork/)

Ревью проекта относительно задания в корневом `README.md` (ShopKMP: KMP-клиент + Ktor-backend + Docker-инфраструктура: PostgreSQL, Keycloak, OpenSearch, Fluent Bit).

**Общая оценка.** Проект в хорошем состоянии: реализованы все сущности и почти все endpoint'ы из контракта, серверный PIN с Argon2 и блокировками, Keycloak-интеграция (JWKS, token exchange), Flyway-миграции, HMAC-подпись webhook'а, защищённое хранение токенов на клиенте (Keychain / EncryptedSharedPreferences), инфраструктура docker-compose с конвейером логов Fluent Bit → OpenSearch, есть тесты backend (включая lockout PIN). Ниже — замечания по убыванию критичности.

---

## 🔴 High

### H1. Глобальный lock сериализует все запросы; блокирующий I/O в корутинах Netty
`backend/src/main/kotlin/com/example/kursovikkmp/backend/ShopStore.kt:961`

Каждый метод `ShopStore` обёрнут в `locked { }` = `synchronized(this)`. Это значит, что **весь API обрабатывает один запрос за раз**: пока один пользователь логинится через Keycloak (сетевой вызов `java.net.http.HttpClient.send`, Auth.kt:267), все остальные запросы — включая публичный каталог — стоят в очереди. Кроме того, блокирующие JDBC-транзакции и HTTP-вызовы выполняются прямо на корутинных потоках Ktor/Netty без `Dispatchers.IO`, что может исчерпать event loop.

**Рекомендация:** убрать глобальный `locked`. Консистентность данных обеспечивать средствами БД: транзакции уже есть, для гонок по остаткам (`createOrder`, `patchStock`, `addCartItem`) использовать `SELECT ... FOR UPDATE` (в Exposed — `.forUpdate()`) или атомарный `UPDATE products SET stock = stock - ? WHERE stock >= ?`. Блокирующие вызовы обернуть в `withContext(Dispatchers.IO)` либо использовать `newSuspendedTransaction(Dispatchers.IO)`.

### H2. Самодельная проверка JWT с обходом проверки audience
`backend/src/main/kotlin/com/example/kursovikkmp/backend/Auth.kt:280-318` (особенно 300-305)

Верификация JWT написана вручную (парсинг, подпись RSA, JWKS-кэш), хотя в зависимостях уже объявлены `ktor-server-auth-jwt` и `jwks-rsa` (backend/build.gradle.kts:32-33,42), а задание прямо описывает `install(Authentication) { jwt("keycloak-jwt") { ... } }`. В самодельной проверке есть логическая дыра: если в токене claim `aud` отсутствует, проверка audience **пропускается** (`if (audValues.isNotEmpty())`), т.е. принимается валидный access-токен, выданный этим realm'ом для *любого* клиента. Также не проверяется `typ` и `nbf`.

**Рекомендация:** заменить ручную верификацию на `ktor-server-auth-jwt` + `JwkProviderBuilder` (как в задании), с жёсткой проверкой `issuer` и `audience`/`azp` (отклонять токен без ожидаемого audience, а не пропускать). Ручную криптографию в auth-коде не писать.

### H3. Каталог: полная выгрузка таблицы в память + N+1 запросы
`ShopStore.kt:370-392` (listProducts), `394-430` (searchProducts), `432-439` (popularProducts), `986-1005` (toProductRecord)

`listProducts`/`searchProducts`/`popularProducts` читают **все** активные товары, затем фильтруют по категории, сортируют и пагинируют в Kotlin. При этом `toProductRecord()` на каждую строку делает два дополнительных запроса (картинки + count отзывов) — классический N+1. На демо-данных незаметно, на реальном каталоге деградирует линейно с размером таблицы, а не страницы. Плюс поиск сделан через SQL `LIKE '%...%'`, тогда как контракт (`GET /products/search`) декларирует полнотекстовый поиск через OpenSearch — сам OpenSearch в compose поднят, но используется только для логов.

**Рекомендация:** перенести фильтрацию/сортировку/пагинацию в SQL (`WHERE categoryId IN (...) ORDER BY ... LIMIT ? OFFSET ?`), картинки подгружать одним запросом `WHERE productId IN (страница)`, счётчик отзывов держать в колонке или агрегировать JOIN'ом. Для поиска — либо реально индексировать товары в OpenSearch (клиент `opensearch-java` указан в задании), либо честно ограничиться Postgres FTS (`to_tsvector`), но не `LIKE` по всей таблице в памяти.

### H4. Расхождение реализации с зафиксированным в задании техстеком
Задание (корневой `README.md`, раздел «Технологический стек backend») фиксирует: Ktor **3.5**, Kotlin 2.3, **JDK 21**, **Koin** (DI), OpenAPI/Swagger UI через Ktor Gradle-плагин, `opensearch-java`, `logstash-logback-encoder`, Testcontainers, структура `plugins/ auth/ users/ catalog/ ...`. Фактически: Ktor **3.4.1** (`gradle/libs.versions.toml`), JVM target **17** (`backend/build.gradle.kts:18`, `Dockerfile:1,18`), DI на backend нет вообще (`ShopStore` создаётся вручную), OpenAPI/Swagger нет, Testcontainers нет, весь backend — 8 файлов в одном пакете. Поскольку README менять нельзя, это оценивается как невыполнение контракта, а не ошибка документации.

**Рекомендация:** поднять версии (Ktor 3.5.x, JDK 21 в toolchain и в Dockerfile — `eclipse-temurin:21-jre-alpine`), внедрить Koin на backend (модуль с `ShopStore`, `KeycloakAuthBackend`, конфигом), подключить генерацию OpenAPI + Swagger UI, разнести код по пакетам `plugins/`, `auth/`, `catalog/` и т.д., добавить хотя бы один интеграционный тест на Testcontainers (PostgreSQL).

---

## 🟠 Medium

### M1. Регистрация неатомарна между БД и Keycloak; 409 от Keycloak «проглатывается»
`ShopStore.kt:24-50`, `Auth.kt:206-236`

Профиль сначала коммитится в локальную БД (со сгенерированным UUID), и только потом создаётся пользователь в Keycloak. Если Keycloak вернул ошибку (или 409 EMAIL_ALREADY_EXISTS — он считается успехом, Auth.kt:233) и последующий login упал, в БД остаётся строка-сирота с email, при этом её `id` не совпадает с `sub` Keycloak — `userByAccessToken` заведёт второго дубля. Повторная регистрация на этот email навсегда даст `409 EMAIL_ALREADY_EXISTS` без существующего аккаунта.

**Рекомендация:** сначала создавать пользователя в Keycloak (409 → честный `409 EMAIL_ALREADY_EXISTS` клиенту), брать `sub` из ответа/Location и уже с ним вставлять профиль в БД; при падении вставки — компенсирующе удалять пользователя в Keycloak.

### M2. Секреты закоммичены в репозиторий
`docker-compose.yml:16,20,22,25`, `docker/keycloak/realm-export.json` (`"secret": "shopkmp_backend_secret"`, `"value": "admin_secret"`)

Пароли БД, admin-учётка Keycloak, client secret и `PAYMENT_WEBHOOK_SECRET` лежат в открытом виде. Для учебного демо терпимо, но это плохая привычка и первый вопрос на любом ревью.

**Рекомендация:** вынести в `.env` (docker compose подхватывает автоматически), закоммитить `.env.example` с плейсхолдерами, `.env` добавить в `.gitignore`. В realm-export секрет клиента параметризовать или пересоздавать при импорте.

### M3. Загрузка аватара: лимит 5 МБ не проверяется, файл не сохраняется, имя файла не валидируется
`Routes.kt:90-105`

Контракт: `PUT /users/me/avatar` — multipart ≤ 5 МБ. Реализация читает multipart, **выбрасывает содержимое**, а в `avatarUrl` записывает `"/uploads/users/{id}/$fileName"` из клиентского `originalFileName` без санитизации (можно передать `../../x` или строку с спецсимволами). Лимит размера не проверяется — можно залить тело любого размера.

**Рекомендация:** проверять `Content-Length`/размер части (429/413 при превышении 5 МБ), сохранять файл (хотя бы в volume) с серверным именем (`uuid().png`), валидировать content-type, а `originalFileName` не использовать в URL вообще.

### M4. Тихий fallback на H2 in-memory при неconfigured БД
`DatabaseFactory.kt:26-44`

Если переменные БД не заданы, backend молча стартует с пустой H2 в памяти. В контейнерной среде опечатка в `POSTGRES_HOST` приведёт к «работающему» приложению, которое теряет все данные при рестарте — заметить это можно нескоро.

**Рекомендация:** разрешать H2-fallback только при `APP_ENV=local`/в тестах, иначе — fail-fast с понятной ошибкой (как уже сделано для Flyway).

### M5. Webhook платежей: нет защиты от replay; в local-режиме проверка полностью отключена
`Routes.kt:313-337`

HMAC-подпись — хорошо (сравнение через `MessageDigest.isEqual` — правильно), но подписывается только тело: перехваченный валидный callback можно повторять бесконечно (например, повторно перевести оплату в CAPTURED). При отсутствии секрета в `APP_ENV=local` подпись не проверяется вовсе — а compose как раз задаёт `APP_ENV: local`, т.е. в демо-контуре webhook открыт.

**Рекомендация:** включить в подписываемую строку timestamp + nonce (заголовки `X-Webhook-Timestamp`/`X-Webhook-Id`), отклонять события старше N минут и уже обработанные `transactionId`. Секрет в compose уже задан — уберите ветку «пропустить проверку», она маскирует ошибки конфигурации.

### M6. Смена пароля не отзывает активные сессии Keycloak
`ShopStore.kt:183-203` (TODO на строке 190)

В Keycloak-режиме после смены пароля старые access/refresh-токены остаются валидными до истечения — украденная сессия переживает смену пароля. В local-режиме сессии отзываются (`sessions.logout`), т.е. поведение двух режимов расходится.

**Рекомендация:** после `changePassword` вызвать Admin API `POST /admin/realms/{realm}/users/{id}/logout` (отзыв offline/refresh-сессий), как и написано в TODO.

### M7. UI-монолит: все экраны в `feature:main`, god-object `MainContainerViewModel`
`feature/main/src/commonMain/kotlin/com/example/kursovikkmp/main/container/` (38 файлов), `MainContainerViewModel.kt:22` (463 строки + 207 строк мапперов)

Заявлена Clean Architecture с фича-модулями, и для auth это выдержано (`auth-data`/`auth-domain`/`auth-ui`), но каталог, корзина, заказы, профиль, устройства и карточка товара живут одним контейнером: `HomeViewModel`, `CartViewModel` и др. — пустые прокси, которые пересылают события в `MainContainerViewModel` и копируют куски его состояния. Вся бизнес-логика шести экранов сосредоточена в одном классе; модули `feature:home`/`feature:profile` содержат только data/domain, UI-слой их не имеет.

**Рекомендация:** довести модульность до конца: каждый экран — свой ViewModel со своим состоянием и прямой зависимостью от `ShopRepository`/`ProfileRepository` (они уже есть), контейнеру оставить только табы/навигацию. Это уберёт связку «каждое нажатие → пересборка состояния всех экранов».

### M8. Token exchange = импersonation: сервисный клиент может выпускать токены за любого пользователя
`Auth.kt:146-156`, `docker-compose.yml:82-85` (`start-dev --features=token-exchange`)

Для PIN-входа используется legacy token exchange c `requested_subject` без subject_token — по сути, право импersonation для клиента `shopkmp-backend`. Это осознанный трейд-офф из задания, но он означает: утечка `KEYCLOAK_CLIENT_SECRET` = полная компрометация всех аккаунтов. Плюс Keycloak в compose работает в `start-dev` (не production-режим).

**Рекомендация:** минимум — ограничить клиента политиками token exchange на стороне Keycloak (кто и для кого может обменивать), хранить client secret как секрет (см. M2), и зафиксировать риск в документации. Для прод-контура — `start` с TLS вместо `start-dev`.

---

## 🟡 Low

### L1. CORS `anyHost()`
`Application.kt:63-72`. Помечено комментарием как допущение для демо — ок, но добавьте конфигурацию через env (`ALLOWED_ORIGINS`), чтобы прод-режим не требовал правки кода.

### L2. Разрыв в нумерации миграций: V1, V2, V3, **V5**
`backend/src/main/resources/db/migration/`. V4 отсутствует — Flyway это переживает, но выглядит как потерянная миграция и путает при ревью истории схемы. Рекомендация: переименовать V5 в V4 (пока схема нигде не развёрнута постоянно) или добавить комментарий, почему номер пропущен.

### L3. `recalculateRating` считает среднее в памяти
`ShopStore.kt:938-945`. Загружает все отзывы товара ради среднего. Рекомендация: `SELECT AVG(rating) FROM reviews WHERE product_id = ?` (в Exposed — `ReviewsTable.rating.avg()`).

### L4. Оракул наличия PIN и коллизия deviceId
`ShopStore.kt:230-237`. Поиск `DevicePin` только по `deviceId` (`firstOrNull`) — коллизия UUID между пользователями отдаст чужую запись (риск признан в комментарии). Разные коды `PIN_NOT_SET`/`INVALID_PIN` позволяют перебирать deviceId. Рекомендация: уникальный индекс по `deviceId` (а не по паре), и одинаковый ответ `401 INVALID_PIN` для «нет записи» и «неверный PIN».

### L5. Отклонения от контракта API в мелочах
- `DELETE /api/v1/auth/pin` требует `deviceId` как query-параметр (`Routes.kt:62-68`), по контракту устройство определяется текущей сессией/телом.
- `CartDto.id = userId`, `updatedAt = now()` вычисляется на лету, а не хранится (`ShopStore.kt:934`) — контракт описывает отдельные поля сущности Cart.
- `GET /auth/session` возвращает `pinEnabled` только если клиент передал `?deviceId=` (`Routes.kt:28-32`) — в контракте параметр не упомянут.

Рекомендация: либо привести к контракту, либо перечислить отклонения в docs (README менять нельзя, но можно завести `docs/api-deviations.md`).

### L6. Самодельный JSON-writer для access-логов
`Application.kt:124-173, 196-197`. Ручная сборка JSON-строки + собственный поток с очередью, при переполнении записи молча теряются (только stderr). В задании для этого указан `logstash-logback-encoder`. Рекомендация: отдельный logback-аппендер с `LogstashEncoder` в файл — меньше кода, корректное экранирование гарантировано.

### L7. Мёртвый код и мелочи
- `List<T>.page(...)` не используется (`ShopStore.kt:1126-1133`).
- `var query` в `listProducts` (`ShopStore.kt:375`) присваивается один раз — предупреждение компилятора.
- `requireUser` бросает `404 USER_NOT_FOUND` (`ShopStore.kt:947-949`) — для `GET /users/me` с валидным токеном логичнее 401.
- В тестах покрыт только backend + один класс клиента (`InMemoryShopRepositoryTest`); у ViewModel'ей клиента тестов нет.

---

## Сводка

| Приоритет | Количество | Ключевая тема |
| --- | --- | --- |
| High | 4 | Глобальный lock, JWT-верификация, N+1/пагинация в памяти, несоответствие техстеку задания |
| Medium | 8 | Атомарность регистрации, секреты в git, webhook replay, H2-fallback, монолитный UI-контейнер |
| Low | 7 | CORS, миграции, мелкие отклонения от контракта, мёртвый код |

Первоочерёдные действия: H1 (убрать глобальный lock — иначе backend однопоточный), H2 (закрыть обход audience), затем M1/M2 как самые дешёвые к исправлению.
