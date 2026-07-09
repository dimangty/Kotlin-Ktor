# Code Review — ShopKMP (`HomeWork/`)

**Scope:** Backend (Ktor 3.5 / Exposed / PostgreSQL), infrastructure (docker-compose, Keycloak, OpenSearch, Fluent Bit) and the Compose Multiplatform client, reviewed against the contract in the root `README.md`.
**Date:** 2026-07-09
**Constraint respected:** `README.md` was **not** modified.

---

## Overall assessment

This is a strong, unusually complete piece of work for a homework project. The backend implements the full contract (auth, PIN, catalog, cart, orders, payments, reviews, addresses), uses real transactions with `forUpdate()` row locks, deterministic lock ordering in checkout to avoid deadlocks, Argon2 hashing, constant-time comparisons, DB-backed webhook idempotency, and a documented `docs/api-deviations.md` that honestly tracks where the implementation diverges from the spec. The client is cleanly modularized (Clean Architecture, per-feature `data/domain/ui`), and stores tokens in `EncryptedSharedPreferences` (Android) / Keychain (iOS), matching the spec.

The findings below are mostly hardening and edge-case items, not fundamental defects. Severity reflects **impact if deployed as-is**, independent of the fact that many trade-offs are already acknowledged in the deviations doc.

---

## 🔴 High

### H1. Order auto-expiry can cancel an order that has an in-flight (AUTHORIZED) card payment
`OrderService.cancelExpiredOrders` (`OrderService.kt:193`) cancels **any** order still in `CREATED` older than `ORDER_EXPIRY_MINUTES` (default 15) and forces its payment to `CANCELLED`. But for card/SBP, `confirmPayment` moves the *payment* to `AUTHORIZED` while the *order* stays `CREATED` until the webhook delivers `CAPTURED`. If the webhook is delayed past the expiry window, the background job cancels the order and returns stock; when the real `CAPTURED` webhook then arrives, `paymentWebhookAtomic` sees the payment is no longer `AUTHORIZED` and throws `409` — money is captured on the gateway but the order is gone and stock was released.

**Recommendation:** Only auto-expire orders whose payment is still `PENDING` (i.e. the user never started paying). Add a join/condition on `payments.status = 'PENDING'` in the expiry query, or skip expiry when an `AUTHORIZED` payment exists. This is a small change and removes a real money/stock inconsistency.

### H2. Token-exchange impersonation is a single point of total compromise
PIN login mints tokens via Keycloak's legacy `token-exchange` with `requested_subject` (`Auth.kt:207`). As the deviations doc states, **if `KEYCLOAK_CLIENT_SECRET` leaks, every account is impersonable.** Mitigations are in place (role-scoped policy, secret from env, TLS, fail-fast compose), so this is residual rather than open — but it remains the highest-blast-radius item in the design.

**Recommendation:** For production, move off the legacy impersonation grant to standard token exchange (Keycloak 24+) with a narrowly-scoped audience, keep the secret in a real secret manager (Vault / cloud KMS) with rotation, and consider a dedicated low-privilege exchange client. Keep documenting it as the top operational risk.

---

## 🟡 Medium

### M1. PIN login has no IP rate limiting
`AuthRateLimiter` (`Application.kt:213`) only guards `/auth/register`, `/auth/login`, `/auth/refresh`. `POST /auth/pin/login` (and `/auth/pin`, `/users/me/change-password`) are not IP-throttled. Per-device lockout (5 attempts → 5-min lock → delete after 3 locks) does bound guessing on a *known* `deviceId`, but there is no protection against high-volume/distributed probing or credential-stuffing-style traffic to the endpoint.

**Recommendation:** Extend the rate limiter to cover `/auth/pin/login` and `/auth/pin*`. Cheap and directly closes the gap.

### M2. Rate-limit key uses the raw socket address
The limiter keys on `call.request.local.remoteAddress` (`Application.kt:223`). Behind any reverse proxy / load balancer this is the proxy IP: all clients share one bucket (mass false lockout) or the limit becomes meaningless. It is also in-memory/single-node (acknowledged for the token store, but the limiter has the same limitation).

**Recommendation:** Derive the client IP from a trusted `X-Forwarded-For` (only when behind a known proxy) and back the counters with Redis for multi-replica correctness.

### M3. `GET /uploads/{path...}` serves avatars with no authentication
`Application.kt:172` serves uploaded files publicly; path-traversal is correctly prevented (`normalize()` + `startsWith`), but avatars (potential PII) are reachable by anyone who knows/guesses the URL. Documented as a deviation.

**Recommendation:** Require auth (or short-lived signed URLs) for `/uploads/users/**`. UUID filenames are obscurity, not access control.

### M4. Product search is `LIKE '%q%'`, not the OpenSearch full-text search in the spec
`searchProducts` (`ShopStore.kt:448`) does `lower(name/description) LIKE '%q%'`. Correct and injection-safe (escapes `%`/`_`/`\`), but a leading-wildcard `LIKE` cannot use an index → full table scan on every search, and it lacks ranking/typo tolerance. OpenSearch is wired only for logs. Documented.

**Recommendation:** For the demo it's acceptable; to scale, add a Postgres `pg_trgm` GIN index or `tsvector` full-text column, or complete the OpenSearch product index the spec describes.

### M5. `popularProducts` loads every active product into memory and sorts in Kotlin
`ShopStore.kt:503` fetches all active products (`selectAll().toList()`) and sorts them application-side by a computed sales key, then `take(limit)`. Fine for the seed catalog, but it does not scale and defeats DB pagination/indexes.

**Recommendation:** Push the sales aggregation, ordering and `LIMIT` into a single SQL query (join `order_items`/`orders`, `GROUP BY`, `ORDER BY sum(quantity) DESC LIMIT n`) with the seed value as a COALESCE fallback.

---

## 🟢 Low

### L1. `docs/api-deviations.md` drifts from reality
The doc states (lines 161–162) that `README1.md` was removed and `.DS_Store` was cleaned — but both are still present in `HomeWork/`. Small, but it undermines trust in an otherwise excellent deviations log.
**Recommendation:** Delete `README1.md` and `.DS_Store` (and confirm `.DS_Store` is actually git-ignored/untracked), or correct the doc.

### L2. JDK target mismatch vs spec
Spec says JDK 21 (LTS); backend compiles to JVM 17 bytecode (toolchain 17) and only the Docker runtime is 21. Documented, harmless, but a divergence from "Kotlin 2.3, JDK 21".
**Recommendation:** Bump `jvmTarget`/toolchain to 21 to match the stated stack, or keep the note — just be consistent.

### L3. Product image generation relies on AWT/ImageIO on `jre-alpine`
`MockImages.generateProductPng` (`Application.kt:351`) draws text with `java.awt.Font`/`BufferedImage`/`ImageIO`. On `eclipse-temurin:21-jre-alpine` (no fontconfig) font rendering commonly fails, so every product image silently falls back to the 1×1 PNG. Headless mode isn't forced either.
**Recommendation:** Set `-Djava.awt.headless=true`, add the alpine font packages, or ship static placeholder assets instead of generating them at runtime.

### L4. cart `priceSnapshot` is overwritten with the current price on every quantity change
In `addCartItem`/`updateCartItem` (`ShopStore.kt:555`, `608`) the snapshot is re-set to the product's current sale price whenever quantity changes, so it isn't a stable snapshot until checkout freezes it into `order_items`. Acceptable, but "snapshot" is a misleading name for a value that re-prices on each edit.
**Recommendation:** Either preserve the first-seen price for the cart lifetime, or document that cart prices intentionally track the live price until order creation.

### L5. Keycloak-mode logout without a refresh token is a silent no-op
`ShopStore.logout` (`ShopStore.kt:125`) only revokes at Keycloak when a `refreshToken` is supplied; otherwise it calls the in-memory `sessions.logout`, which does nothing in Keycloak mode, leaving the access token valid until `exp`.
**Recommendation:** Fall back to the admin "logout all sessions" call (already implemented as `logoutAllSessions`) when no refresh token is provided.

### L6. Test coverage is narrow relative to the API surface
Three test files cover auth, PIN lockout and the checkout happy path (incl. a real-Postgres integration test — good). Reviews, cart edge cases (`OUT_OF_STOCK`, inactive product), `ADDRESS_IN_USE`, webhook replay/idempotency, and refund/cancel stock accounting are untested.
**Recommendation:** Add focused tests for the state machines (order/payment transitions) and the idempotency/stock-return paths — those are where the subtle bugs (see H1) live.

### L7. `patchStock` / admin endpoints have no audit trail
Admin mutations (`/products/{id}/stock`, `/orders/{id}/status`, `/payments/{id}/refund`) are correctly gated on a token-derived `isAdmin` (good — role is not taken from a client header), but nothing records *who* did them.
**Recommendation:** Log admin actions with the acting `userId` and traceId for later forensics.

---

## What's done well (worth keeping)

- **Concurrency:** consistent `forUpdate()` locking, deterministic product lock ordering in checkout, atomic webhook dedup via a unique constraint + SQLSTATE `23505` handling.
- **Auth hardening:** Argon2 for PIN/password, constant-time (`MessageDigest.isEqual`) comparisons, JWKS caching with kid-rotation handling, full JWT validation (alg/iss/aud/exp/nbf/signature), admin role derived only from the verified token.
- **Error-oracle avoidance:** PIN "not set" and "wrong PIN" both return `401 INVALID_PIN` (documented, deliberate).
- **Webhook security:** HMAC over `timestamp:webhookId:body`, timestamp window + nonce dedup — stronger than the spec asked for.
- **Secrets hygiene:** compose uses `:?error` fail-fast for every secret, `.env.example` placeholders, no secrets in the committed realm export.
- **Client:** secure token storage per platform, clean module boundaries, sane cleartext policy limited to loopback dev hosts.

---

## Suggested priority

1. **H1** — quickest real-bug fix (guard expiry by payment status).
2. **M1 / M2** — extend rate limiting to PIN login and fix the IP-key behind a proxy.
3. **M3** — put auth in front of `/uploads`.
4. **L1** — reconcile the deviations doc with the actual tree.
5. Everything else as scaling/scope work (M4, M5, L3, L6).
