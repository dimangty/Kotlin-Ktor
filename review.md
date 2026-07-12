# Code Review — ShopKMP (HomeWork)

Дата: 2026-07-11. Область: backend (Ktor + Exposed + Flyway), инфраструктура (docker-compose, Keycloak, OpenSearch, Fluent Bit), клиент (KMP: core/*, feature/*), CI. Сверка с ТЗ в корневом `README.md`.

**Общий вывод:** проект в очень хорошем состоянии. Реализован полный REST-контракт из ТЗ (auth/PIN/token exchange, каталог, корзина, заказы, адреса, платежи с webhook, отзывы), схема БД соответствует ERD, есть Flyway-миграции, идемпотентность заказов, HMAC-подпись webhook с защитой от replay, PIN-lockout, rate limiting, Testcontainers-тесты (63 теста, последний прогон зелёный), CI с detekt. Токены на клиенте хранятся в Keychain / EncryptedSharedPreferences — как требует ТЗ. Найденные замечания ниже, сгруппированы по критичности.

---

## High

### H1. Backend не сможет установить TLS-соединение с Keycloak в собранном docker-compose контуре

**Где:** `docker-compose.yml` (`KEYCLOAK_URL: https://keycloak:8443`), `docker/keycloak/entrypoint.sh`, `backend/.../Auth.kt` (`HttpClient.newHttpClient()`), `Application.kt` (`JwkProviderBuilder`).

**Проблема.** Keycloak при старте генерирует **самоподписанный** сертификат (`openssl req -x509 ...` в entrypoint.sh) в volume `keycloak_tls`, который смонтирован **только в контейнер keycloak**. Контейнер `app` ходит на `https://keycloak:8443` стандартным `java.net.http.HttpClient` и `JwkProviderBuilder` — без кастомного truststore (в коде и в compose нет ни `javax.net.ssl.trustStore`, ни `JAVA_TOOL_OPTIONS`, ни SSLContext-override). Дефолтный truststore JRE не доверяет самоподписанному сертификату, поэтому каждый вызов Keycloak (JWKS, register, login, refresh, token exchange) должен падать с `SSLHandshakeException` → весь auth-контур неработоспособен при `docker compose up` с дефолтными переменными. HTTP при этом выключен (`--http-enabled=false`), так что fallback на http внутри сети тоже недоступен.

*Оговорка:* вывод сделан статическим анализом; стоит подтвердить запуском стека (`docker compose up` → `POST /api/v1/auth/register`).

**Рекомендация (варианты по убыванию корректности):**
1. Смонтировать `keycloak_tls` (read-only) и в `app`, при старте контейнера импортировать `server.crt.pem` в truststore (`keytool -importcert` в entrypoint) и передать `-Djavax.net.ssl.trustStore=...` через `JAVA_TOOL_OPTIONS`.
2. Генерировать сертификат от локального CA и добавить CA в оба контейнера.
3. Для демо-контура: включить HTTP только на внутренней docker-сети (`KEYCLOAK_SCHEME=http`, `--http-enabled=true`, порт наружу не публиковать), оставив HTTPS для хостового 8443. Тогда явно задокументировать это в `docs/api-deviations.md`.

---

## Medium

### M1. `KeycloakAuthBackend.principal()` разбирает JWT без проверки подписи

**Где:** `backend/.../Auth.kt:233-254`, вызывается из `UserService.userByAccessToken`.

**Проблема.** Метод декодирует payload и доверяет `sub`/`roles` без криптографической проверки. Сегодня это неэксплуатируемо: в Keycloak-режиме все защищённые маршруты обёрнуты в `authenticate("keycloak-jwt")` (подпись проверяет ktor через JWKS), а fallback-ветки `requireUser`/`/uploads/users` достижимы только при `keycloak == null`. Но `ShopStore.userByAccessToken` — публичная точка входа: один новый маршрут, вызвавший её в Keycloak-режиме, = полный обход аутентификации. Это «мина» в одном рефакторинге от инцидента.

**Рекомендация:** проверять подпись внутри `principal()` тем же `JwkProvider` (или переиспользовать верификатор из `Application.kt`), либо бросать исключение, если метод вызван при `keycloak != null` вне тестов. Как минимум — предупреждающий KDoc + тест, фиксирующий, что маршруты не вызывают его в Keycloak-режиме.

### M2. CORS: `allowHost()` по умолчанию разрешает только схему `http`

**Где:** `Application.kt:151-153`.

**Проблема.** В Ktor `allowHost(host)` без параметра `schemes` допускает только `http://host`. Любой боевой web-origin из `ALLOWED_ORIGINS` (https) не пройдёт preflight — CORS-конфигурация фактически не работает для production-сценария, ради которого и сделана.

**Рекомендация:** парсить значение с указанием схемы (`allowHost(hostWithoutScheme, schemes = listOf("https"))`), либо принимать в `ALLOWED_ORIGINS` полные origin'ы и раскладывать на host+scheme.

### M3. Rate limiter: `X-Forwarded-For` принимается только для IPv4

**Где:** `AuthRateLimiter.clientIp()` — регэксп `^\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}$`.

**Проблема.** За доверенным прокси клиенты с IPv6-адресами не распознаются → все попадают в общий bucket по IP прокси. Один злоумышленник исчерпывает лимит `register` (3/мин) и `login` (5/мин) для **всех** пользователей — простой DoS на вход в систему. Дополнительно берётся *первый* элемент XFF, который контролируется клиентом при цепочке из нескольких прокси.

**Рекомендация:** поддержать IPv6 (проверять через `InetAddress`/`InetAddresses`-парсер, а не регэксп), и брать первый адрес **справа**, не принадлежащий доверенным прокси, а не первый слева.

### M4. Несогласованная финализация платежа при отмене заказа

**Где:** `OrderService.cancelOrder` (AUTHORIZED → `REFUNDED`) vs `OrderService.cancelExpiredOrders` (AUTHORIZED → `CANCELLED`).

**Проблема.** Один и тот же бизнес-случай — отмена заказа с авторизованным платежом — даёт разные конечные статусы платежа в зависимости от того, кто отменил (пользователь или фоновая задача). Ни один путь не выполняет void/refund на стороне шлюза (для демо допустимо, но у захолдированных средств останется «висящая» авторизация).

**Рекомендация:** выделить общий helper «отменить заказ + финализировать платёж» с единой матрицей переходов; для AUTHORIZED зафиксировать один статус (логичнее `REFUNDED`/`VOIDED`) и отметить в `api-deviations.md`, что вызов шлюза — заглушка.

### M5. Отклонение от заявленного в ТЗ стека/структуры backend не задокументировано полностью

**Где:** весь `backend/` vs корневой `README.md` (раздел «Технологический стек backend»).

**Проблема.** ТЗ обещает: пакет `ru.shopkmp` со структурой `plugins/ auth/ users/ catalog/ ...`, DI на Koin, OpenAPI «генерация из кода Gradle-плагином Ktor». Реализация: один плоский пакет `com.example.kursovikkmp.backend` (28 файлов), ручное связывание зависимостей без Koin, статический `openapi.json` из ресурсов. Это осознанные и разумные упрощения, но `docs/api-deviations.md` покрывает в основном API-контракт — деviations по стеку (кроме поиска) не зафиксированы. Для проверки работы по ТЗ это заметное расхождение.

**Рекомендация:** добавить в `api-deviations.md` раздел «Stack deviations» (пакет, DI, OpenAPI), либо привести код к заявленному: разложить по подпакетам `auth/ users/ catalog/ cart/ orders/ payments/ reviews/ db/ plugins/` — это же снимет и замечание L3 про god-фасад.

### M6. Доступ к аватарам: код противоречит документации

**Где:** `Application.kt` (`/uploads/users/{path...}` — только владелец или admin), `docs/api-deviations.md` («all authenticated users can view avatars»).

**Проблема.** Документ говорит, что любой аутентифицированный пользователь видит аватары, код возвращает 403 всем, кроме владельца. Если аватар когда-либо появится в чужом UI (отзывы, «мои устройства» и т.п.) — будет битая картинка. Сейчас страдает только консистентность, но одно из двух точно неверно.

**Рекомендация:** выбрать поведение и синхронизировать: либо ослабить проверку до «любой Bearer», либо поправить строку в deviations-доке.

---

## Low

### L1. `docs/api-deviations.md` устарел в части поиска

Шапка документа: «Search uses PostgreSQL FTS … OpenSearch is wired only for logs». Фактически `SearchService` сначала запрашивает OpenSearch (с fallback на PG FTS), а `CatalogService.createProduct/updateProduct/deleteProduct` синхронизируют индекс; при старте выполняется bulk-index. Документ описывает предыдущую итерацию.
**Рекомендация:** обновить абзац: «OpenSearch — primary, PostgreSQL FTS — fallback при недоступности/пустом результате».

### L2. README (HomeWork) ссылается на несуществующий корневой `Dockerfile`

Раздел «Инфраструктура запуска» перечисляет «`Dockerfile` для контейнера backend API», но в корне HomeWork его нет — сборка идёт через `docker/backend/Dockerfile` (комментарий внутри него тоже ссылается на «корневой Dockerfile»). Работоспособности не мешает, но инструкция вводит в заблуждение.
**Рекомендация:** поправить формулировку в HomeWork/README и комментарий в Dockerfile (корневой `README.md` по условию не трогать).

### L3. `ShopStore` — фасад на ~300 строк чистого делегирования

Все маршруты получают `ShopStore`, который пробрасывает вызовы в 8 сервисов 1:1. Плюс дублирующиеся импорты (`selectAll` и явно, и через `org.jetbrains.exposed.sql.*`).
**Рекомендация:** передавать сервисы в route-функции напрямую (или ввести лёгкий DI — Koin и так заявлен в ТЗ), фасад удалить; почистить wildcard-импорты (detekt-правило `WildcardImport`).

### L4. Дублирование кода регистрации и `Application.module()`

`ShopStore.register`: ветки Keycloak/local повторяют одну и ту же обработку `23505` с retry `isAdmin=false` и rollback-очисткой; `insertUser`-вызовы повторяются 4 раза. В `Application.module()` блок из 8 регистраций маршрутов продублирован в if/else по `keycloak != null`.
**Рекомендация:** извлечь `insertUserHandlingAdminRace(...)`, а список маршрутов — в приватную функцию `Route.protectedApi(store, audit)` и вызывать её в обеих ветках.

### L5. Локальный auth-режим: `LOCAL_JWT_SECRET` не даёт обещанной стабильности сессий

Предупреждение обещает «stable local sessions» при заданном `LOCAL_JWT_SECRET`, но `TokenService.userId()` отвергает токен, если `jti` отсутствует в in-memory map (`Token revoked`), а map пуста после рестарта; refresh-токены тоже in-memory. Т.е. сессии инвалидируются рестартом в любом случае. Только локальный режим, поэтому Low.
**Рекомендация:** либо убрать jti-проверку для не-отозванных токенов (хранить только blacklist отозванных), либо честно поправить текст предупреждения.

### L6. Мелочи производительности и API-гигиена

- `PaymentService.cleanupExpiredWebhooks`: select всех истёкших id + удаление по одному; достаточно одного `deleteWhere { processedAt less cutoff }`.
- `CatalogService.updateProduct`: до 7 отдельных UPDATE по одной строке — можно собрать в один `update { }`.
- Rate-limit префикс `/auth/pin` заодно троттлит `GET /auth/pin/devices` (лимит 10/мин на IP) — вероятно, непреднамеренно.
- Ownership-нарушения (`ORDER_FORBIDDEN`, `ADDRESS_FORBIDDEN`, `PAYMENT_FORBIDDEN`) возвращают 403 и подтверждают существование чужого ресурса; ТЗ для заказов это допускает, но для адресов/платежей единообразнее отдавать 404 (UUID-перебор маловероятен — потому Low).

### L7. Гигиена репозитория и Docker-сборки

- `misc/` с файлами `0.jpg, 1.png, 2.png, 3.png` в корне — непонятные артефакты; перенести в `docs/images` или удалить.
- `docker/backend/Dockerfile` не копирует `gradle.properties` → builder работает без `org.gradle.jvmargs=-Xmx4096M`, `configuration-cache` и `kotlin.code.style` (сборка может отличаться от локальной; на слабом CI-хосте возможен OOM Gradle-демона). Добавить `COPY gradle.properties .`.
- CI не собирает Docker-образ — стоит добавить job `docker build -f docker/backend/Dockerfile .`, чтобы ловить расхождения контекста (как раз случай выше).

---

## Что сделано хорошо (стоит сохранить)

- **Безопасность:** Argon2id для PIN и паролей, HMAC-webhook с timestamp+nonce и `MessageDigest.isEqual`, PIN-lockout с эскалацией (5 попыток → блокировка, 3 блокировки → удаление PIN), отзыв PIN с другого устройства, серверная генерация имён файлов аватаров + magic-bytes валидация + защита от path traversal, secrets через `:?err` в compose, отдельный низкопривилегированный клиент для token exchange, аудит-лог админ-действий в отдельный индекс OpenSearch.
- **Целостность данных:** сортированный `FOR UPDATE` при списании остатков (анти-deadlock), идемпотентность `POST /orders` и `POST /cart/items` по `Idempotency-Key` с обработкой гонки через unique-index + savepoint, снапшот адреса и цен в заказе (продукт можно удалять без потери истории — `order_items.product_id` без FK, имя/цена скопированы), sequence для человекочитаемых номеров заказов, фоновая отмена просроченных заказов с возвратом остатков.
- **Тесты и CI:** 63 теста, включая e2e-сценарии, SQL-инъекции в поиске, идемпотентность, webhook-подписи, ownership; Testcontainers для PostgreSQL; CI: build + tests + detekt.
- **Клиент:** Keychain/EncryptedSharedPreferences для токенов (по ТЗ), миграция deviceId на UUID v4, чистая модульная структура core/feature с разделением data/domain/ui.
- Отдельный плюс — сам файл `docs/api-deviations.md`: культура фиксации осознанных отклонений от контракта.

## Приоритет исправлений

1. **H1** — проверить запуск стека и починить TLS-доверие app→Keycloak (без этого не работает основной сценарий ТЗ).
2. **M1, M2, M3** — быстрые точечные правки в auth/CORS/rate-limiter.
3. **M4–M6** — согласованность бизнес-логики и документации.
4. **Low** — по мере рефакторинга.
