# Code Review — ShopKMP

Ревью проекта `HomeWork/` относительно задания в `README.md` (README не изменялся).
Дата: 2026-07-10. Область: backend (Ktor), клиент (Compose Multiplatform), инфраструктура (Docker/Keycloak/OpenSearch), тесты, документация.

---

## Общая оценка

Проект заметно сильнее типовой курсовой работы. Все 12 пользовательских сценариев MVP из README реализованы end-to-end: регистрация и вход через Keycloak, серверный PIN с Argon2id, блокировками и отзывом устройств, каталог/поиск/карточка, корзина, оформление заказа с транзакционным резервом остатков, история заказов, профиль и его редактирование, смена PIN. Бэкенд закрывает весь заявленный REST-контракт `/api/v1`, включая идемпотентность (`Idempotency-Key`), подписанный webhook оплаты с защитой от replay, rate limiting, аудит админ-действий и конвейер логов Fluent Bit → OpenSearch.

Отдельно стоит отметить зрелые практики: секреты только через `.env` с fail-fast (`:?`) в docker-compose, non-root пользователь и healthcheck в Dockerfile, Flyway-миграции, токены на клиенте в EncryptedSharedPreferences (Android) и Keychain (iOS), честный документ `docs/api-deviations.md` с перечнем отклонений от контракта.

Основные проблемы сосредоточены на **клиенте**: архитектура главного экрана перегружает сеть и подвержена гонкам состояния, ошибки сети молча схлопываются в пустые списки, деньги считаются в `Double` вопреки контракту README. На бэкенде найден один реальный дефект в Redis-ветке rate limiter'а.

---

## 🔴 High

### H1. `buildState` перезагружает все данные приложения на каждое UI-событие

**Где:** `feature/main/.../MainContainerViewModel.kt:167-382`

Каждое событие — включая **каждое нажатие клавиши** в поле поиска (`OnCatalogQueryChanged`), каждое изменение количества в корзине, каждое переключение таба — вызывает `buildState()`, который последовательно выполняет: `getCategories()`, `getProducts(query)` **и ещё раз** `getProducts()` без фильтра, `getPopularProducts()`, `getCartItems()`, `getProfile()`, `getPinDevices()`, `getOrders()`. При этом `getCartItems()` (`BackendShopRepository.kt:57-71`) делает **N+1**: отдельный `GET /products/{id}` на каждую позицию корзины. Итого один символ в поиске = 10+ последовательных HTTP-запросов; ввод слова из 7 букв = ~70 запросов.

**Рекомендация:** разделить состояние по табам и загружать данные лениво — только для активного таба и только то, что изменилось. Поиск обернуть в debounce (300–500 мс) через `snapshotFlow`/`MutableStateFlow` + `debounce()` + `collectLatest`. Категории/профиль кэшировать. Для корзины возвращать данные о товарах в самом `CartDto` (бэкенд уже отдаёт `name`, `priceSnapshot`, `imageUrl` — клиент их игнорирует и перезапрашивает товары).

### H2. Гонки состояния: `updateStateSuspend` не сериализует конкурентные обновления

**Где:** `core/mvvm/.../BaseViewModel.kt:70-74`, использование в `MainContainerViewModel.processUiEvent`

```kotlin
protected fun updateStateSuspend(transform: suspend TState.() -> TState) {
    viewModelScope.launch {
        _stateFlow.update { stateFlow.value.copy(state = transform.invoke(state)) }
    }
}
```

Две проблемы:
1. Каждое событие запускает независимую корутину. Два быстрых события (например, два нажатия клавиш) запускают два параллельных `buildState()`; каждый читает `state` в начале своей работы и целиком перезаписывает его в конце. Побеждает та корутина, что завершилась **позже**, а не та, что стартовала позже — свежий ввод пользователя может быть перезаписан устаревшим состоянием (потерянные символы в поиске, «откат» количества в корзине).
2. Внутри `update { ... }` используется `stateFlow.value` вместо параметра лямбды `it` — это ломает CAS-семантику `MutableStateFlow.update` и делает её бессмысленной.

**Рекомендация:** внутри `update` использовать `it`. Обработку событий сериализовать: `Channel<UiEvent>` + один consumer, либо `Mutex` вокруг `transform`, либо для поиска — `collectLatest` (отмена устаревшей загрузки). Долгие загрузки не должны жить внутри «read-modify-write» всего состояния — загружать данные отдельно и вливать в состояние атомарными точечными `copy`.

### H3. Redis-ветка rate limiter'а никогда не отклоняет запрос (Lua boolean → nil)

**Где:** `backend/.../AuthRateLimiter.kt:122-139`

```lua
return count <= tonumber(ARGV[2])
```

По правилам Redis Lua-`false` конвертируется в **nil-ответ**, а не в `0`. Когда лимит превышен, `jedis.eval(...)` возвращает `null`, каст `as Long` бросает NPE, `runCatching` его глотает и уходит в fallback `inMemoryAllow()` — а там **отдельный счётчик, который начинает считать с нуля**. Итог: при исправно работающем Redis фактический лимит удваивается (limit в Redis + limit в памяти), Redis-ветка не отклоняет ни одного запроса, каждый over-limit запрос пишет ложный WARN «Redis rate-limit check failed». В multi-replica развёртывании распределённое ограничение (ради которого Redis и добавлялся) фактически не работает — остаётся только per-instance память. Существующий `AuthRateLimiterTest` проверяет лишь сценарий недоступного Redis, поэтому баг не пойман.

**Рекомендация:** возвращать из Lua числа: `if count <= tonumber(ARGV[2]) then return 1 else return 0 end`, сравнивать `== 1L`. Добавить тест deny-ветки с реальным Redis (testcontainers), отделить «Redis ответил отказом» от «Redis недоступен».

---

## 🟡 Medium

### M1. Ошибки сети молча схлопываются в пустые данные

**Где:** `feature/home/home-data/.../BackendShopRepository.kt` (все методы), `MainContainerViewModel`

`RemoteResult.Error` везде превращается в `emptyList()` / `null` / `false`. Последствия: при обрыве сети пользователь видит **пустую корзину** (выглядит как потеря товаров) и пустой каталог без индикации ошибки и кнопки «повторить»; при отказе checkout показывается одно универсальное «Не удалось оформить заказ», хотя сервер возвращает структурированные коды (`OUT_OF_STOCK` со списком позиций, `ADDRESS_NOT_FOUND`, `CART_IS_EMPTY`), а `RemoteResult.Error.ServerError` уже переносит `errorCode` и `details` (M6 в сетевом слое). В `BaseViewModel` есть готовая LCE-инфраструктура (fullscreen error, no-internet, retry) — но главный контейнер её не использует: `loadScreenData()` не переопределён.

**Рекомендация:** прокидывать `RemoteResult` (или доменный `Result` с типом ошибки) до ViewModel; для каталога/корзины показывать error-state с retry через существующий `LceStateManager`; в checkout маппить `errorCode` на человеческие сообщения («Товар X закончился…»). Это же прямо адресует боль ЦА «50+: неочевидные статусы» из README.

### M2. Деньги как `Double` на клиенте; сумма корзины считается клиентом вопреки README

**Где:** `BackendShopRepository.kt:276-277` (`toRubDouble`), `MainContainerViewModel.kt:204` (`cartTotal = cartItems.sumOf { … }`), `formatRub`

README (§Cart): «каждый мутирующий метод возвращает корзину целиком с пересчитанным `totalAmount`, чтобы клиент не считал сумму сам». Бэкенд это выполняет (BigDecimal, `buildCart`), в репозитории даже есть `getCartTotal()` — но `MainContainerViewModel` его не вызывает и суммирует `Double`-цены на клиенте. Двоичный `Double` для денег даёт классические артефакты вида `11479.999999999998`, а «своя» сумма может разойтись с серверным `totalAmount` (например, для позиций с `isAvailable=false`, которые сервер исключает из итога).

**Рекомендация:** отображать `totalAmount` из `CartDto`/`getCartTotal()`. Цены хранить как строку с сервера или в минорных единицах (`Long` копейки); `Double` оставить только там, где число не участвует в расчётах.

### M3. Пагинация не реализована на клиенте — видны только первые 20 товаров и 20 заказов

**Где:** `core/network/.../ShopApi.kt` (`getProducts`, `searchProducts`, `getOrders` не передают `page`/`size`; `priceMin`/`priceMax`/`sort` тоже недоступны)

README задаёт контракт списков с пагинацией и сортировкой (`sort: price_asc…`, `priceMin/priceMax`). Бэкенд всё это поддерживает, клиент — нет: каталог и история заказов молча обрезаются первой страницей (20 элементов), фильтр по цене и сортировка недоступны из UI.

**Рекомендация:** добавить параметры пагинации в `ShopApi`, на UI — постраничную подгрузку по скроллу (`LazyColumn` + порог) с использованием `totalPages` из `PageResponse`.

### M4. README обещает поиск через OpenSearch, реализован PostgreSQL FTS

**Где:** `backend/.../SearchService.kt`; README §3 («Полнотекстовый поиск через индекс OpenSearch»), §Архитектурное видение («OpenSearch для мониторинга и поиска»)

Реализация — `tsvector`/`websearch_to_tsquery('russian')` с LIKE-fallback: технически добротно, но это отклонение от заявленного в README стека. Оно честно задокументировано в `docs/api-deviations.md` как «Stack-Level Deviation», однако README — это проверяемый контракт задания, и OpenSearch в нём фигурирует именно как поисковый бэкенд (при этом контейнер OpenSearch уже поднят и используется для логов).

**Рекомендация:** либо доделать индексацию товаров в OpenSearch (индекс `products`, синхронизация при CRUD товара, запрос `multi_match` в `SearchService` с fallback на PG) — инфраструктура уже есть; либо явно проговорить отклонение при защите со ссылкой на api-deviations.md.

### M5. Привилегия admin не отзывается и извлекается из ролей любого клиента

**Где:** `backend/.../UserService.kt:24-29`, `Routes.kt:392-410` (`extractRolesFromJWTPrincipal`)

1. `isAdminFromToken = principal.roles.contains("admin") || existing[isAdmin]` — флаг только повышается и синхронизируется в БД; после отзыва роли `admin` в Keycloak пользователь остаётся админом в `users.is_admin` навсегда (эскалация без пути отката, кроме ручного UPDATE).
2. Роли собираются из `realm_access` **и всех** `resource_access.*.roles` — роль `admin` любого стороннего клиента в realm даёт админ-доступ к этому API.

**Рекомендация:** брать роль только из `realm_access` (или `resource_access[<свой clientId>]`); `is_admin` в БД либо не хранить вовсе (доверять токену на каждый запрос), либо синхронизировать в обе стороны, включая снятие.

### M6. История заказов показывает неверные способ оплаты и адрес

**Где:** `BackendShopRepository.kt:185-203` (`OrderDto.toDomain`)

Для загруженных с сервера заказов `paymentMethod = paymentMethodOverride ?: ShopPaymentMethod.Card` — все исторические заказы отображаются как «Карта», даже оплаченные СБП или при получении. Если `getAddresses()` вернул ошибку (см. M1), в поле адреса показывается сырой UUID `deliveryAddressId`.

**Рекомендация:** добавить `paymentMethod` в `OrderDto` бэкенда (данные есть в `PaymentsTable`, join тривиален) — заодно уберётся костыль `paymentMethodOverride`. Адрес — отдавать в заказе сразу текстом (снимок адреса на момент заказа корректнее и по смыслу: адрес могут отредактировать после доставки).

### M7. Свободный ввод адреса с эвристическим парсингом фабрикует данные

**Где:** `BackendShopRepository.kt:233-259` (`toAddressRequest`), экран корзины

Адрес доставки — одно текстовое поле, которое режется по запятым: при двух частях дом становится `"1"`, при одной — `city = street = введённая строка`. В БД попадают выдуманные данные, по которым курьер повезёт заказ. README-эскиз даёт этому основание (одно поле в wireframe), но контракт `Address` — структурный.

**Рекомендация:** отдельные поля «Город / Улица / Дом / Квартира» на checkout (или выбор из сохранённых адресов через существующий `GET /addresses`), клиентская валидация вместо подстановки значений по умолчанию.

### M8. Нет тестов на ключевую клиентскую логику

**Где:** `feature/main` — 0 тестов; тесты есть только в `auth-data`, `home-data`, `remoteresult`, `network`

Самый большой и самый рискованный модуль клиента (весь UI-флоу: корзина, checkout, профиль, PIN-устройства) не покрыт вовсе — гонки из H2 и регрессии buildState нечем поймать. Бэкенд покрыт заметно лучше (order flow, PIN lockout, rate limiter, Postgres integration).

**Рекомендация:** unit-тесты `MainContainerViewModel` с фейковым `ShopRepository` (checkout: пустой адрес, OUT_OF_STOCK, успех; изменение количества; переключение табов), тест на debounce/отмену поиска после исправления H1/H2.

---

## 🟢 Low

### L1. `register()`: любые SQL-ошибки маппятся в `EMAIL_ALREADY_EXISTS`, тройное дублирование вставки

**Где:** `backend/.../ShopStore.kt:69-155`

В catch-ветках не-`23505` SQLState тоже превращается в `409 EMAIL_ALREADY_EXISTS` — при, например, обрыве соединения с БД пользователь получит «email уже занят». Блок `UsersTable.insert {…}` скопирован трижды.
**Рекомендация:** не-23505 ошибки пробрасывать как 500; вставку вынести в приватную функцию.

### L2. `MainContainerViewModel` — god object; слой use case отсутствует

463 строки на все табы; `CartViewModel`/`CatalogViewModel` и пр. — тонкие прокси, пересылающие события обратно в контейнер. Заявленная в README Clean Architecture на клиенте формально трёхслойная (ui/domain/data), но domain — только интерфейсы репозиториев без use case'ов, а вся бизнес-логика — в одном VM.
**Рекомендация:** после разделения состояния по табам (H1) перенести логику в per-tab VM; для составных сценариев (checkout) — use case в domain.

### L3. NPE-риск `idempotencyKey!!` в catch-ветке createOrder

**Где:** `backend/.../OrderService.kt:149`

Если unique violation случится при запросе **без** `Idempotency-Key` (например, коллизия номера заказа), `idempotencyKey!!` бросит NPE и клиент получит 500 вместо исходной ошибки.
**Рекомендация:** `if (idempotencyKey.isNullOrBlank()) throw e` перед обращением к таблице.

### L4. `backgroundScope` не отменяется при остановке приложения

**Где:** `backend/.../Application.kt:89-114`

Фоновые циклы (order expiry, webhook/idempotency cleanup) не привязаны к `ApplicationStopping` (в отличие от логов). Для graceful shutdown/тестов корутины продолжают крутиться.
**Рекомендация:** `environment.monitor.subscribe(ApplicationStopping) { backgroundScope.cancel() }`.

### L5. detekt объявлен, но не подключён; нет CI

`detekt = "1.23.8"` есть в `libs.versions.toml`, но плагин не применён ни в одном модуле; каталога `.github/workflows` нет — тесты и сборка не запускаются автоматически.
**Рекомендация:** подключить detekt в root build, добавить минимальный GitHub Actions workflow: `./gradlew build` (backend tests + commonTest) на PR.

### L6. Admin-audit лог не отправляется в OpenSearch

**Где:** `docker/fluent-bit/fluent-bit.conf` — только `shopkmp.access.log`

`ADMIN_AUDIT_LOG_PATH` пишется в тот же volume, но Fluent Bit его не читает — аудит-события недоступны в Dashboards, хотя это самые ценные записи для мониторинга.
**Рекомендация:** второй `[INPUT] tail` с тегом `shopkmp.audit` и отдельным `Logstash_Prefix`.

### L7. Схема H2 (SchemaUtils) может дрейфовать от Flyway-миграций

**Где:** `backend/.../DatabaseFactory.kt:89-97`

Локальный/тестовый режим создаёт таблицы из Exposed-моделей, продовый — из SQL-миграций; частичные индексы (V14) и tsvector (V12) в H2 отсутствуют, поведение отличается. Риск смягчён наличием `PostgresIntegrationTest`, но остаётся.
**Рекомендация:** прогонять smoke-набор бизнес-тестов на testcontainers-Postgres регулярно (в CI из L5); H2 оставить только для быстрого локального старта.

### L8. Версии инфраструктурных образов подотстали

`opensearch:2.11.1` / `dashboards:2.11.1` — конец 2023 года, есть известные CVE; `fluent-bit:3.1` тоже не последний.
**Рекомендация:** поднять до актуальной 2.x-линейки и зафиксировать digest'ы.

### L9. Косметика клиентской сессии

`BackendSession.markPinConfigured` пишет литералы `"just_now"` / `"today"` как «last used» (`BackendSession.kt:39-43,62`) — это не данные, а плейсхолдеры представления; реальный `lastUsedAt` уже есть в `GET /auth/pin/devices`.
**Рекомендация:** хранить timestamp и форматировать на UI, локально — только факт наличия PIN.

---

## Соответствие README (сводно)

| Требование README | Статус |
| --- | --- |
| 12 сценариев MVP | ✅ реализованы все (10 экранов + устройства PIN) |
| REST-контракт `/api/v1`, формат ошибок, коды | ✅ полностью, отклонения задокументированы в `docs/api-deviations.md` |
| Keycloak + JWT, отдельный PostgreSQL для Keycloak | ✅ включая TLS и injection секретов в realm |
| Серверный PIN: Argon2id, попытки, блокировки, отзыв устройств | ✅ + анти-oracle коды ошибок |
| PostgreSQL + миграции | ✅ Flyway, 15 миграций |
| Поиск через OpenSearch | ⚠️ реализован на PostgreSQL FTS (M4) |
| Fluent Bit → OpenSearch → Dashboards | ✅ access-лог; audit-лог не подключён (L6) |
| «Клиент не считает сумму корзины» | ⚠️ нарушено на клиенте (M2) |
| Пагинация списков | ⚠️ только на бэкенде (M3) |
| Docker / docker-compose | ✅ non-root, healthchecks, fail-fast секреты, порты на 127.0.0.1 |

**Приоритет исправлений:** H1 → H2 → M1 (клиентский UX-контур), H3 (одна строка Lua), затем M2/M3/M6.
