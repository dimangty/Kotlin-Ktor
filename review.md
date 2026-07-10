# ShopKMP — Code Review

Review of the ShopKMP project (`HomeWork/`) against the specification in the root `README.md`.
Scope: Kotlin/Ktor backend (`backend/`), Compose Multiplatform client (`composeApp/`, `core/`, `feature/`),
and the local infrastructure (`docker-compose.yml`, `docker/`).

> **Overall assessment.** The backend is mature and has clearly been through several review cycles: it uses
> Argon2id hashes, JWT/Keycloak auth, transactional order/stock handling with `SAVEPOINT`, idempotency keys,
> webhook signature verification, price snapshots, admin audit logging, rate limiting, and a documented set of
> deviations in `docs/api-deviations.md`. The findings below are mostly robustness/consistency issues rather than
> critical security holes. Severity is judged by user impact on the MVP scenarios listed in `README.md`.

Because the task forbids editing `README.md`, every recommendation that would otherwise touch the contract is
phrased as "adjust the implementation" or "record the deviation in `docs/api-deviations.md`".

---

## 🔴 High

### H1. `createPin` does not handle the unique-`deviceId` constraint → HTTP 500 on a core MVP flow
**Where:** `backend/.../UserService.kt` `createPin()`; index `device_pins_device_idx` in `V5__unique_device_pin_device_id.sql` / `Tables.kt:145`.

`createPin` checks existence with the pair `(userId, deviceId)` and then inserts:

```kotlin
val existing = DevicePinsTable.selectAll().where {
    (DevicePinsTable.userId eq uuidFrom(userId)) and (DevicePinsTable.deviceId eq deviceId)
}.singleOrNull()
if (existing != null) throw ApiException(Conflict, "PIN_ALREADY_SET", ...)
DevicePinsTable.insert { ... }   // no 23505 handling
```

But there are **two** unique indexes: `(userId, deviceId)` **and** `deviceId` alone. The check only covers the
first, so the `INSERT` can still violate `device_pins_device_idx` and throw an unhandled
`ExposedSQLException` (SQLSTATE `23505`), which the global `StatusPages` handler turns into
`500 INTERNAL_ERROR`. This happens in two realistic cases:

- **Concurrency:** a mobile client double-taps "Создать PIN" (MVP scenario #3) → two requests both pass the
  `existing == null` check → the second insert 500s instead of returning `409 PIN_ALREADY_SET`.
- **Shared device:** user B sets a PIN on a `deviceId` for which user A already has a PIN → 500 instead of a
  clean `409`.

This is inconsistent with the rest of the codebase, which carefully maps `23505` to a clean status in
`register`, `createOrder`, `addCartItem`, and the webhook handler.

**Recommendation.** Wrap the `insert` in a `try/catch (ExposedSQLException)` and, when `sqlState == "23505"`,
throw `ApiException(Conflict, "PIN_ALREADY_SET", ...)` — mirroring the existing pattern in `OrderService.createOrder`.
Consider dropping the redundant `(userId, deviceId)` index if `deviceId` is globally unique, so the two checks
can't diverge.

---

## 🟡 Medium

### M1. OpenAPI omits `ON_DELIVERY`, but the backend and the README wireframe both support it
**Where:** `Application.kt` (`CreateOrderRequest` schema ≈ line 896) vs. `Models.kt:179/182`, `PaymentService.confirmPayment` (`ON_DELIVERY` branch), and the README "Корзина и оформление" wireframe (`Оплата: [ Карта / СБП / При получении ]`).

The published OpenAPI restricts `CreateOrderRequest.paymentMethod` to `["CARD", "SBP"]`, yet:
- the Kotlin `PaymentMethod` enum and the `Payment` entity include `ON_DELIVERY`,
- `confirmPayment` has a dedicated `ON_DELIVERY` → `CAPTURED` + order `PAID` path,
- the README checkout screen explicitly offers "При получении".

A client generated from the spec cannot offer cash-on-delivery even though the server fully supports it.

**Recommendation.** Add `ON_DELIVERY` to the OpenAPI `CreateOrderRequest.paymentMethod` enum in `Application.kt`
so the spec matches the implementation and the README wireframe.

### M2. iOS client base URL is hard-coded to `http://127.0.0.1:8080` and is not configurable
**Where:** `core/network/src/iosMain/.../NetworkSettings.ios.kt`.

Android resolves the server via `BuildConfig.SERVER_URL` (debug/release split), but iOS returns a hard-coded
cleartext loopback URL. On a physical device `127.0.0.1` is the phone itself, so the app only works in the
simulator, and cleartext HTTP requires an ATS exception. There is no build-time/env indirection as on Android.

**Recommendation.** Read the iOS base URL from `Info.plist` / an xcconfig (debug vs. release) the same way
Android uses `BuildConfig`, and keep cleartext limited to local/debug builds. Document the expectation in
`docs/api-deviations.md`.

### M3. Search/popular run on PostgreSQL FTS while the README architecture advertises OpenSearch search
**Where:** `SearchService.kt`, `CatalogService.kt`, migrations `V11`/`V12`; README §"Product" (`через индекс OpenSearch`) and §"Архитектурное видение".

Product search and "popular" are implemented with PostgreSQL `tsvector` + `pg_trgm`, not OpenSearch; OpenSearch
is used only for the logging pipeline. This is already called out at the top of `docs/api-deviations.md`, but the
root README still presents OpenSearch as the search backend, so a reader of the README alone will be misled.

**Recommendation.** Since the README can't be edited, make the deviation impossible to miss — keep/expand the
prominent note in `docs/api-deviations.md` and add a one-line pointer in the OpenAPI `description` for
`/products/search`. (Longer term, wiring the OpenSearch search path would close the gap for real.)

---

## 🟢 Low

### L1. `validatePin` doesn't reject a birth-date PIN as the README promises
**Where:** `ShopStore.kt` `validatePin()`; README §PinService ("не дата рождения из профиля").

`validatePin` enforces length (4–6), digits-only, not-all-identical, and a trivial-sequence blocklist, but there
is no birth-date check — and the profile schema has no birth-date field to check against.
**Recommendation.** Either drop the birth-date promise when documenting PIN rules in
`docs/api-deviations.md`, or, if the check is wanted, add a `birthDate` field and validate against it.

### L2. Two Dockerfiles can drift
**Where:** root `Dockerfile` and `docker/backend/Dockerfile` (compose uses the latter).

The header comment says the two are "identical", but nothing enforces that, so they can silently diverge.
**Recommendation.** Keep a single Dockerfile and have the other be a symlink/`include`, or delete the unused
root `Dockerfile`, to avoid maintaining two build definitions.

### L3. OpenSearch security plugin disabled in compose
**Where:** `docker-compose.yml` (`DISABLE_SECURITY_PLUGIN: "true"`, dashboards security disabled).

Fine for a local demo, but there's no guard/label making it obvious this must never be reused as-is beyond local.
**Recommendation.** Add a comment in `docker-compose.yml` stating the OpenSearch security plugin is disabled for
local demo only, consistent with the existing CORS/`APP_ENV` guard style.

### L4. In-memory rate limiter is per-instance
**Where:** `Application.kt` `AuthRateLimiter` (in-memory fallback when `REDIS_URL` is unset).

The Redis path is distributed and correct; the fallback bucket map is per-process, so limits are not enforced
across replicas. Acceptable for the demo (compose provides Redis), worth noting for horizontal scaling.
**Recommendation.** Log a warning when falling back to the in-memory limiter (mirroring the `LOCAL_JWT_SECRET`
warning) so operators know limits are node-local.

### L5. Local `TokenService` invalidates all sessions on restart
**Where:** `Auth.kt` `TokenService` (jti stored in an in-memory map; missing jti ⇒ `TOKEN_REVOKED`).

Only relevant to the non-Keycloak local mode, and already warned about via the `LOCAL_JWT_SECRET` message.
**Recommendation.** No change needed for the demo; keep the existing warning. Just make sure the client handles
the resulting `401` by silently redirecting to the login screen.

---

## What already looks good (kept for balance)

- **Auth & secrets:** Argon2id for passwords and PINs; JWKS-cached Keycloak JWT verification scoped to the
  configured client; secrets sourced from env with `:?` guards in compose.
- **Ordering integrity:** stock reservation, price snapshots (`order_items.price_snapshot`), deterministic
  product lock ordering to avoid deadlocks, `SAVEPOINT`-based idempotency, and stock restoration on cancel/expiry.
- **Payments:** state machine (`PENDING→AUTHORIZED→CAPTURED`, `FAILED/REFUNDED/CANCELLED`), HMAC-signed webhook
  with replay protection (`X-Webhook-Timestamp`/`-Id`, `processed_webhooks`), admin-only refunds with audit log.
- **File uploads:** size limit, magic-byte format detection, path-traversal guards, and per-user ownership
  enforcement on `/uploads/users/**`.
- **Docs & tests:** thorough `docs/api-deviations.md`, an OpenAPI/Swagger spec, and ~48 backend tests including a
  Postgres/testcontainers integration suite and PIN-lockout coverage.

---

## Summary

| Severity | Count | Items |
|---|---|---|
| 🔴 High | 1 | H1 (createPin 500 on constraint) |
| 🟡 Medium | 3 | M1 (ON_DELIVERY in OpenAPI), M2 (iOS base URL), M3 (search backend vs README) |
| 🟢 Low | 5 | L1–L5 |

The single most impactful fix is **H1** — a few lines to map the `deviceId` unique-constraint violation to
`409 PIN_ALREADY_SET`, matching the pattern already used everywhere else in the codebase.
