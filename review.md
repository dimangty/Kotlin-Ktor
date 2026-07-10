# Code Review — ShopKMP (HomeWork)

**Scope:** implementation in `HomeWork/` reviewed against the specification in the root `README.md`.
**Date:** 2026-07-10
**Reviewer:** automated code review

> Note: `README.md` is treated as the authoritative, read-only contract and was **not** modified.

---

## Summary

This is a strong, mature submission. The backend implements essentially the full API surface described in the README (auth + Keycloak, server-side PIN with lockout, catalog, cart, orders, payments, addresses, reviews), uses real infrastructure (PostgreSQL + Exposed + Flyway, HikariCP, Argon2id, JWKS verification, Redis-backed rate limiting), ships an end-to-end Docker Compose stack (Postgres, Keycloak, OpenSearch, Dashboards, Fluent Bit, Redis), and has a substantial test suite (~42 tests + a Postgres/Testcontainers integration test). Mobile clients correctly store tokens in EncryptedSharedPreferences (Android) / Keychain (iOS), matching the spec.

The team also maintains `docs/api-deviations.md`, which already honestly documents most divergences from the contract. That is excellent practice and reduces the severity of several items below (a documented, deliberate trade-off is not the same as an unnoticed bug).

The findings below are grouped **High / Medium / Low**, each with a concrete recommendation. Where an item is already acknowledged in `api-deviations.md`, that is noted.

---

## High

### H1. Token-exchange impersonation is the central security risk; Keycloak pinned to 23.0 (legacy grant)
PIN login relies on Keycloak token exchange with `requested_subject` (legacy impersonation). The service client can mint tokens for **any** user, so a leak of `KEYCLOAK_CLIENT_SECRET` / `KEYCLOAK_PIN_EXCHANGE_SECRET` compromises every account (`Auth.kt: tokenExchange`, `docker-compose.yml`, `docs/api-deviations.md` §M8). The compose file pins `quay.io/keycloak/keycloak:23.0`, which only supports the legacy impersonation exchange — the standard, audience-scoped token exchange requires Keycloak 24+.

- **Already documented** as the "top operational risk" with partial mitigations (separate low-privilege `shopkmp-pin-exchange` client, `token-exchange` role restriction, `.env`-injected secrets, `:?error` fail-fast).
- **Recommendation:** Upgrade Keycloak to 24+ and migrate off the legacy impersonation grant to standard token exchange with a narrowly-scoped audience. Move secrets to a real secret manager (Vault / cloud KMS) with automated rotation, and replace the self-signed TLS cert with a CA-signed one before any non-demo use.

### H2. User-controlled input flows into hand-built SQL strings
`searchProducts` interpolates the search term into a raw SQL string passed to `exec(...)`, relying on manual escaping (`'` → `''`, `\` → `\\`) before `websearch_to_tsquery('russian', '$safeQuery')` (`ShopStore.kt:474-497`). `popularProducts` similarly interpolates a timestamp literal (`ShopStore.kt:520-533`). The current escaping happens to block injection, but:
- the backslash doubling is actually **incorrect** under PostgreSQL's default `standard_conforming_strings=on` (a backslash is already literal), so it can silently alter the query text;
- any future edit to these strings can reintroduce an injection hole, because the safety lives in ad-hoc escaping rather than the driver.

- **Recommendation:** Use bound parameters — `exec(sql, args = listOf(VarCharColumnType() to term))` — instead of string interpolation, for both the tsquery term and the cutoff timestamp. This removes the injection surface and the escaping-correctness question entirely.

### H3. Registration assumes Keycloak honors the client-supplied user `id`
`register` generates a UUID client-side, sends it as the Keycloak user `id`, and inserts a local profile row keyed by that same UUID (`ShopStore.kt:43-76`, `Auth.kt: createKeycloakUser`). If Keycloak ever ignores or rewrites the supplied `id`, the JWT `sub` on the subsequent login will not match the local row; `userByAccessToken` will then **lazily create a second profile** for the real `sub` (`ShopStore.kt:149-176`), orphaning the first and losing the phone/full-name captured at registration. There is no reconciliation path.

- **Recommendation:** Don't trust the supplied id — after `createKeycloakUser`, read the created user's real id back from Keycloak (or derive it from the login token's `sub`) and use that as the primary key for the profile insert. Add a test that asserts `register` → `login` → `GET /users/me` returns one consistent id.

---

## Medium

### M1. Indefinite stock reservation for AUTHORIZED-but-uncaptured payments
The background sweeper cancels only `CREATED` orders whose payment is still `PENDING` (`OrderService.kt: cancelExpiredOrders`). A CARD/SBP order that reached `AUTHORIZED` via `POST /payments/{id}/confirm` but never receives a capture webhook stays `CREATED` forever with stock reserved. This is a deliberate choice (documented) to avoid money/stock inconsistency, but it leaves a real leak.
- **Recommendation:** Add a separate, longer timeout for `AUTHORIZED` payments that voids the authorization (mock gateway call) and then releases the stock, so reservations can't be held indefinitely.

### M2. Fast test suite runs on H2, not the real Flyway/PostgreSQL schema
`DatabaseFactory` builds the H2 schema via `SchemaUtils.create` (Exposed), bypassing the Flyway migrations (`DatabaseFactory.kt:47-96`). As a result the unit suite does **not** exercise PG-specific behavior: the `tsvector` trigger and `pg_trgm` index (V11/V12), CHECK constraints (`rating 1..5`), the `order_number_seq` start value, `timestamptz` casts (V7), and the circular `orders ↔ payments` FKs. Only `PostgresIntegrationTest` (checkout, Docker-gated) touches the real schema.
- **Recommendation:** Expand Testcontainers coverage to run the core flows (auth, search, orders, payments, reviews) against real PostgreSQL + Flyway in CI, so "green" reflects production behavior. Keep H2 for fast local iteration only.

### M3. Static OpenAPI spec is significantly out of sync with the real routes
`openApiSpecJson` in `Application.kt` documents a subset of endpoints. Missing (non-exhaustive): `POST/PATCH/DELETE /cart/items`, `POST /orders/{id}/cancel`, `GET /orders/{id}`, `POST /payments/{id}/confirm`, `POST /payments/{id}/refund`, `GET /payments/{id}`, `PUT/DELETE /addresses/{id}`, `PUT/DELETE /auth/pin`, `GET/DELETE /auth/pin/devices/...`, `POST /products/{id}/reviews`, `GET /products/{id}`, `PUT /users/me/avatar`. Swagger UI therefore misrepresents the API.
- **Recommendation:** Either adopt the Ktor OpenAPI Gradle-plugin generation the README calls for, or complete the static spec and add a test that fails when a registered route has no documented path.

### M4. Any authenticated user can fetch any other user's avatar
`GET /uploads/users/**` only checks that the caller has a valid token, not that the file belongs to them (`Application.kt:204-226`). UUID filenames provide obscurity, not authorization.
- **Recommendation:** Enforce ownership — the `{userId}` segment in the path must equal the token subject (or the user must be admin). This is a small change and closes a real (documented) cross-user read.

### M5. No idempotency on order/cart mutations
`POST /orders` and `POST /cart/items` have no idempotency key. A double-tap or client retry after a timeout creates a duplicate order (and a duplicate `Payment`), decrementing stock twice.
- **Recommendation:** Accept an `Idempotency-Key` header on `POST /orders` (and ideally cart writes), persist it, and return the original result on replay.

### M6. `CORS anyHost()` is only gated by an env flag
When `CORS_ALLOW_ALL=true`, the server allows any origin together with the `Authorization` header (`Application.kt:109-122`). The code comment warns against production use, but a single misconfigured env var opens it.
- **Recommendation:** Refuse to enable `anyHost()` unless `APP_ENV` is `local`/`test`, and log a loud warning. Prefer an explicit `ALLOWED_ORIGINS` allowlist everywhere else.

---

## Low

### L1. `api-deviations.md` claims `README1.md` "has been removed", but it still exists on disk
`README1.md` (a stale copy of the spec) is present in the working tree (though correctly untracked/gitignored). The doc statement is inaccurate.
- **Recommendation:** Delete the local `README1.md` or correct the note; keep `README.md` as the single source of truth.

### L2. Local-mode JWT secret is random when unset
`TokenService` generates a random `LOCAL_JWT_SECRET` if none is provided, invalidating all tokens on restart (`Auth.kt:38-44`). It warns, and this only affects local/test mode.
- **Recommendation:** Fine as-is; optionally fail fast in non-local mode if the secret is missing.

### L3. Brand / package divergence from the spec
Project is `KursovikKMP` / package `com.example.kursovikkmp` rather than the README's `ShopKMP` / `ru.shopkmp` (documented, cosmetic).
- **Recommendation:** Rename before any external release; no functional impact now.

### L4. `ShopStore` remains a ~1,255-line god object
`OrderService`/`PaymentService` were extracted (good), but catalog, cart, users, addresses, reviews, PIN and token logic still live in one class.
- **Recommendation:** Continue the domain split (and adopt Koin on the backend as the README specifies) to match the intended `plugins/auth/catalog/...` structure.

### L5. Bundled/omitted stack pieces vs. README (all documented)
Search via PostgreSQL (`tsvector`/`pg_trgm`) instead of OpenSearch; `/health` only instead of Micrometer metrics; custom `AccessLog` instead of `logstash-logback-encoder`; manual DI instead of Koin; static Swagger UI instead of plugin generation.
- **Recommendation:** Acceptable for the demo and clearly logged; list them as explicit "next steps" so reviewers of the spec aren't surprised.

### L6. Android client uses cleartext HTTP to the emulator host
`defaultServerUrl()` returns `http://10.0.2.2:8080` (dev-only, matches the app stub).
- **Recommendation:** Ensure the release build points at HTTPS and that a network-security-config forbids cleartext outside debug.

---

## What is done well

- **Concurrency & integrity:** consistent `forUpdate()` row locking, deterministic product-lock ordering in checkout to avoid deadlocks, unique indexes for cart/reviews/device-PIN, FK constraints mirrored in both Flyway and Exposed, and DB-backed webhook de-duplication with HMAC + timestamp + nonce replay protection.
- **Auth hardening:** Argon2id for passwords and PINs, server-side PIN lockout with escalating locks and eventual deletion, JWKS verification with rotation-aware caching, audience/`azp` checks, and rate limiting across auth endpoints (Redis-backed with in-memory fallback and `X-Forwarded-For` handling behind trusted proxies).
- **Correctness details:** price snapshots frozen into `order_items` at checkout, nullable product rating recomputed on review changes, path-traversal guards on file serving, and admin actions gated by token roles (not client headers) with an audit log.
- **Honesty:** `docs/api-deviations.md` is a genuinely useful, candid record of trade-offs.

---

## Suggested priority order

1. H2 (parameterize SQL) and H3 (fix registration id reconciliation) — small, high-value correctness/security fixes.
2. M4 (avatar ownership) and M5 (order idempotency) — small changes closing real gaps.
3. M2 (Postgres in CI) — raises confidence in everything else.
4. H1 (Keycloak 24+ / token-exchange migration) — larger, required before production.
5. Remaining Medium/Low items as cleanup.
