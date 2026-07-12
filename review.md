# Ревью проекта ShopKMP (HomeWork)

Дата: 2026-07-12. Область ревью: backend (Ktor), клиент (Compose Multiplatform), инфраструктура (docker-compose, Keycloak, OpenSearch, Fluent Bit), CI, тесты. Задание — корневой `README.md` (не изменялся).

**Общая оценка.** Проект существенно превосходит объём ДЗ: реализован полный REST API по контракту, PIN-вход через token exchange, идемпотентность заказов, rate-limiting с Redis, Flyway-миграции, Swagger, CI с detekt и Testcontainers. Известные отклонения честно задокументированы в `docs/api-deviations.md`. Замечания ниже — то, что осталось поверх уже проделанной работы.

---

## High

### H1. Healthcheck и entrypoint Keycloak полагаются на `curl`/`openssl`, которых нет в стоковом образе Keycloak 26
`docker-compose.yml:114` (healthcheck через `curl`) и `docker/keycloak/entrypoint.sh` (`openssl req`, `curl` для health-wait и выдачи роли token-exchange) выполняются **внутри** контейнера `quay.io/keycloak/keycloak:26.0`. Официальные образы Keycloak 22+ собраны на ubi9-micro и не содержат ни `curl`, ни `openssl`. Если они действительно отсутствуют, `entrypoint.sh` упадёт на генерации сертификата (`set -euo pipefail`), healthcheck никогда не станет healthy, и весь стек не поднимется (`app` ждёт `keycloak: service_healthy`).

**Рекомендация.** Проверить `docker compose up` на чистой машине. Надёжный вариант: собрать маленький кастомный образ Keycloak (multi-stage: ubi9 c curl/openssl → копирование в KC-образ) либо генерировать TLS-сертификат в отдельном init-контейнере, писавшем в volume `keycloak_tls`; healthcheck заменить на probe без curl, например `bash -c 'exec 3<>/dev/tcp/127.0.0.1/9000 ...'` через management-порт или `kc.sh` health-опции.

### H2. Backend использует пароль master-админа Keycloak в рантайме
`Auth.kt:457-471` — `adminAccessToken()` получает токен через password grant `admin-cli` от имени `KEYCLOAK_ADMIN`/`KEYCLOAK_ADMIN_PASSWORD` (master realm) для создания/удаления пользователей и смены пароля. Полные креды администратора всего инстанса Keycloak живут в env приложения — компрометация контейнера `app` даёт контроль над всеми realm'ами. Это блаcт-радиус больше, чем задокументированный риск token exchange (M8 в `api-deviations.md`).

**Рекомендация.** Завести confidential-клиент в realm `shopkmp` с service account и минимальными ролями `realm-management: manage-users` (+ `view-users`), получать токен через client credentials grant. `KEYCLOAK_ADMIN_PASSWORD` убрать из окружения `app` в `docker-compose.yml` (он нужен только самому Keycloak и entrypoint'у).

### H3. Возврат средств при отмене заказа — заглушка: БД говорит REFUNDED, шлюз ничего не делает
`OrderService.kt:315-325` (`finalizePaymentOnCancel`) переводит `AUTHORIZED/CAPTURED → REFUNDED` только в БД; вызова void/refund платёжного шлюза нет (признано в `api-deviations.md`). Для оплаченного заказа это финансовое расхождение: клиент видит «возврат», деньги реально не возвращены; фоновый `cancelExpiredOrders` делает то же массово.

**Рекомендация.** Ввести интерфейс `PaymentGatewayClient` (confirm/void/refund) с mock-реализацией для демо, а переход в `REFUNDED` выполнять только по подтверждению шлюза (webhook/поллинг), с промежуточным статусом `REFUND_PENDING`. Минимум — не позволять `CANCELLED` заказу иметь `REFUNDED` платёж без записи о транзакции возврата.

### H4. `LceStateManager` и `TopBarStateManager` — Koin-синглтоны, разделяемые всеми ViewModel
`Di.mvvm.kt` регистрирует их как `single`, а каждый `BaseViewModel` в `init` подписывается на общий `lceState`/`topBarState` и копирует их в свой `stateFlow` (`BaseViewModel.kt:80-93`). В `MainContainerScreen` одновременно живут HomeViewModel, CatalogViewModel, CartViewModel, ProfileViewModel и др. — loading/ошибка одного экрана «протекает» в состояние всех остальных; `initCheckInternetAction` перезатирается последней созданной VM; `initializeIsRootScreen(true)` от корневого экрана остаётся выставленным для всех.

**Рекомендация.** Сделать `LceStateManager`/`TopBarStateManager` per-screen: `factory` в Koin (и создавать в конструкторе VM), либо Koin scope на экран, либо хранить LCE-состояние прямо в `ScreenState` конкретной VM. Заодно уйдёт скрытая связность через `getKoin().inject` в базовом классе (Service Locator вместо конструкторной инъекции — сложнее тестировать).

---

## Medium

### M1. Остаточный риск token exchange (impersonation) — признанный «top operational risk»
Митигаций уже много (отдельный клиент `shopkmp-pin-exchange`, роль `token-exchange`, `:?err` fail-fast для секретов), но утечка `KEYCLOAK_PIN_EXCHANGE_SECRET` по-прежнему означает выпуск токенов за любого пользователя (`Auth.kt:247-262`).

**Рекомендация.** Довести задокументированный план: секреты в Vault/KMS с ротацией; алёртинг в Keycloak на аномальную частоту token-exchange (event listener → OpenSearch, дашборд уже есть); рассмотреть ограничение exchange по списку client scopes/ролей целевого пользователя (не выдавать admin-токены через exchange).

### M2. Стек backend отступает от ТЗ: плоский пакет, ручной DI, статический OpenAPI, нет Micrometer
ТЗ требует Koin, доменные пакеты `plugins/auth/users/...`, генерацию OpenAPI Gradle-плагином Ktor и микрометрики (`README.md`, раздел «Технологический стек backend»). Фактически — 23 файла в одном пакете `com.example.kursovikkmp.backend`, ручная сборка зависимостей в `Application.kt:79-92`, `openapi.json` в ресурсах, из мониторинга только `/health*`. Отклонения задокументированы, но остаются несоответствием заданию.

**Рекомендация.** Поэтапно: (1) разнести файлы по пакетам `auth/users/catalog/cart/orders/payments/reviews/db` — переименование без изменения логики; (2) подключить Koin для сервисов (клиент уже на Koin — паттерн знаком); (3) добавить `ktor-server-metrics-micrometer` + Prometheus registry (эндпоинт `/metrics`); (4) переключить OpenAPI на генерацию плагином, статический файл оставить как fallback.

### M3. Логирование ошибок backend — `System.err.println` без уровней, формата и traceId
Во всех сервисах и фоновых задачах (`Application.kt:112,118,126,134`, `Auth.kt`, `AuthRateLimiter.kt` и др.) ошибки пишутся в stderr плоским текстом. В OpenSearch уезжают только access- и audit-логи; ошибки приложения в конвейер наблюдаемости не попадают, соотнести их с `traceId` запроса нельзя. ТЗ явно требует Logback + logstash-logback-encoder.

**Рекомендация.** Завести SLF4J-логгер (Logback уже в classpath у Ktor), настроить JSON-encoder в файл `/var/log/shopkmp/shopkmp.app.log`, добавить третий tail-input в `fluent-bit.conf`, прокидывать `traceId` через MDC в Monitoring-интерцепторе.

### M4. Глобально-уникальный `Idempotency-Key` (V15) даёт HTTP 500 при коллизии между пользователями
PK — `(key, user_id, endpoint)`, но V15 добавил уникальный индекс по `key`: повтор ключа другим пользователем или на другом endpoint падает с `INTERNAL_ERROR` (признано в `api-deviations.md`). 500 на валидный по сути запрос — некорректная семантика и потенциальный DoS-вектор (можно «занять» чужой ключ, если ключи предсказуемы).

**Рекомендация.** Либо убрать глобальный индекс V15 и оставить скоуп `(key, user_id, endpoint)` (стандартная семантика Stripe-style идемпотентности), либо ловить нарушение уникальности и отвечать `409 IDEMPOTENCY_KEY_CONFLICT` с понятным сообщением.

### M5. Модульная структура клиента не работает на границы: все экраны живут в `feature/main/.../container`
Есть модули `feature/profile/{data,domain}`, `feature/home/{home-data,home-domain}`, но UI и ViewModel'и каталога, корзины, заказов, профиля, устройств, карточки товара — ~35 файлов — лежат в одном пакете `main.container` модуля `feature/main`. `MainContainerViewModel.kt` — 796 строк. Границы фич декларированы, но не соблюдаются; `feature/main` фактически god-module.

**Рекомендация.** Перенести экраны в свои фичи (`feature/profile/ui`, `feature/cart`, `feature/orders`, ...), контейнеру оставить только табы и навигацию. `MainContainerViewModel` разрезать по обязанностям (поиск, сессия, корзинный бейдж) — тесты `MainContainerViewModelTest` подскажут швы.

### M6. Fluent Bit без `DB` — рестарт коллектора дублирует все логи в OpenSearch
`docker/fluent-bit/fluent-bit.conf`: оба tail-input имеют `Read_from_Head true` и не имеют `DB` (файла позиции). Любой перезапуск fluent-bit перечитывает лог с начала — дубликаты документов в `shopkmp-logs-*`/`shopkmp-audit-*`, метрики по логам искажаются.

**Рекомендация.** Добавить `DB /var/log/shopkmp/flb_access.db` (volume уже смонтирован, но `:ro` — понадобится отдельный writable volume под state) и `Mem_Buf_Limit`; опционально `Rotate_Wait` для ротации.

### M7. Тестовое покрытие неровное: платёжный и корзинный домены backend, а также большинство клиентских VM без тестов
Backend: 7 тестовых классов, но целенаправленных тестов на `CartService` (слияние при гонке insert/update), `PaymentService` (webhook: подпись, окно времени, дедуп, переходы статусов) нет — а это самые рискованные места. Клиент: тесты есть у `RequestExecutor`, `AuthServiceImpl`, `MainContainerViewModel`, home-data; Pin/Login/Cart/Checkout VM — без тестов. `PostgresIntegrationTest` покрывает только checkout.

**Рекомендация.** Приоритет: (1) unit-тесты webhook-пути `PaymentService` (валидная/невалидная подпись, replay, идемпотентность); (2) конкурентный `addCartItem`; (3) `PinViewModel`/`LoginViewModel` (сценарии attemptsLeft/lockedUntil — уникальная логика проекта); (4) расширить Postgres-интеграцию на PIN-login и отмену заказа со стоком.

---

## Low

### L1. Захардкоженные английские строки UI при русской аудитории
`BaseViewModel.kt:158-249` («Serialization error», «Something went wrong, please try again later», «Error», «OK») и `LceStateManager` («Something went wrong») минуют `StringsService`, хотя механизм локализации есть и используется. Рекомендация: перенести в ресурсы `StringResource`, дефолт — русский.

### L2. Два пути обновления состояния в `BaseViewModel` с разной синхронизацией
`updateState` пишет напрямую, `updateStateSuspend` — под `stateMutex` (`BaseViewModel.kt:68-78`). `MutableStateFlow.update` сам по себе атомарен (CAS), так что mutex защищает только от чередования suspend-трансформаций; смешение двух путей делает гарантии неочевидными. Рекомендация: оставить один путь (CAS-`update` без mutex достаточно, если трансформации чистые) и задокументировать контракт.

### L3. Дублирование маршрута `/uploads/users/{path...}` в `Application.kt`
Ветки keycloak/локального режима (`Application.kt:289-346`) повторяют ~40 строк (резолв пути, проверка владельца, отдача файла). Рекомендация: извлечь общий helper `serveUserUpload(call, userId, isAdmin)`; различаться должен только способ аутентификации.

### L4. CI: лишний dind-сервис и двойной прогон тестов
`.github/workflows/ci.yml`: job `postgres-integration` объявляет service `docker:dind` с privileged и монтированием host-сокета — на `ubuntu-latest` Docker уже есть, сервис не используется. Job `test` запускает `:backend:test`, затем `./gradlew test` прогоняет backend-тесты повторно. Рекомендация: убрать dind-сервис; в `test` оставить один вызов `./gradlew test`.

### L5. PATCH `/cart/items/{productId}` создаёт позицию, если её не было
`CartService.kt:121-128` — PATCH с `quantity > 0` для отсутствующей позиции делает insert. По контракту PATCH меняет существующую позицию; логичнее `404 CART_ITEM_NOT_FOUND`. Также `buildCart` в `updateCartItem`/`removeCartItem` выполняется во второй транзакции после мутации — ответ может включать параллельные изменения (безопасно, но неатомарно). Рекомендация: вернуть 404 для отсутствующей позиции; `buildCart` вызывать внутри той же транзакции.

### L6. Рантайм-образ backend — JDK вместо JRE
`docker/backend/Dockerfile:19` использует `eclipse-temurin:21-jdk-alpine`; ТЗ упоминает `21-jre-alpine`. JRE-образ меньше и с меньшей поверхностью атаки; `keytool`, нужный entrypoint'у, в JRE есть. Рекомендация: перейти на `21-jre-alpine`.

### L7. Мелочи конфигурации
- `AuthRateLimiter.kt:36-40`: при разборе `REDIS_URL` игнорируется имя пользователя (Redis 6 ACL `user:pass@host` работать не будет) и нет поддержки `rediss://`. Рекомендация: `JedisPool(cfg, URI.create(url))` — конструктор с URI разбирает всё сам.
- Пароль truststore `changeit` захардкожен в `docker/backend/entrypoint.sh` и `docker-compose.yml` — приемлемо (там только публичные сертификаты), но стоит пометить комментарием, что это не секрет.
- `TokenService` (локальный режим) хранит refresh-токены в памяти — уже задокументировано; для ДЗ достаточно.
- Брендинг `KursovikKMP`/`com.example.kursovikkmp` вместо `ShopKMP`/`ru.shopkmp` — задокументировано, косметика.

---

## Что сделано хорошо (для баланса)

- **Безопасность продумана глубоко для учебного проекта**: Argon2id для PIN, защита от перебора (lockout + rate limit + Redis), HMAC-подпись webhook с timestamp/nonce, защита от path traversal в uploads, ownership-проверки, секреты через `:?err`, аудит-лог админ-действий.
- **Транзакционность заказа** — блокировки `forUpdate` в детерминированном порядке (анти-deadlock), savepoint + повтор по уникальному ключу идемпотентности, снапшоты цены и адреса, фоновая отмена просроченных заказов с возвратом стока.
- **Честный лог отклонений** `docs/api-deviations.md` — редкая практика; ревью по нему делать легко.
- **Клиент**: refresh под Mutex с cooldown, токены в EncryptedSharedPreferences/Keychain (ровно по ТЗ), единый `RemoteResult` c обработкой `attemptsLeft`/`lockedUntil`.
- **CI**: build/test/detekt/postgres-integration/docker-build — полный набор для ДЗ.
