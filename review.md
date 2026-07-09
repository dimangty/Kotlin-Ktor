# Code Review — ShopKMP (`HomeWork/`)

Reviewed against the specification in the root `README.md`. Scope: backend (Ktor/Exposed), infrastructure (Docker, Keycloak, OpenSearch/Fluent Bit), and client network/config layers.

## Summary

This is a strong, defensively-engineered submission. The backend is transaction-aware (`forUpdate()` row locks, deadlock-safe ordered product locking in checkout), input is validated, secrets are externalized to `.env` with fail-fast `:?` syntax, path-traversal is handled in both upload and image routes, and known gaps are honestly catalogued in `docs/api-deviations.md`. Tests cover the critical PIN-lockout and checkout flows.

The findings below are mostly hardening and consistency issues rather than blocking defects. Severity reflects real-world impact; several items are already acknowledged as intentional trade-offs in the deviations log and are re-flagged here only for completeness.

---

## 🔴 High

### H1. Webhook nonce and payment update are not atomic → lost captures
**Where:** `Routes.kt:296-306` (`paymentRoutes` webhook) + `ShopStore.kt:1013-1031` (`markWebhookProcessed` / `removeWebhookNonce`), `ShopStore.kt:974-996` (`paymentWebhook`).

`verifyWebhookSignature` inserts the nonce (`markWebhookProcessed`) in **its own transaction**, and `store.paymentWebhook(...)` runs in a **separate** transaction afterwards. If the process crashes (or the DB connection drops) after the nonce is committed but before the payment/order update commits, the webhook is permanently recorded as processed. Any gateway retry then hits `409 ALREADY_PROCESSED`, so the payment stays `AUTHORIZED` and the order never reaches `PAID` — an unrecoverable stuck order. The `catch { removeWebhookNonce }` only covers exceptions inside the same request, not a crash.

**Recommendation:** Perform the dedup insert and the payment/order state transition inside a **single** `transaction {}` so they commit or roll back together. The unique-constraint insert on `processed_webhooks` then doubles as the idempotency guard within that transaction.

### H2. Token-exchange impersonation blast radius
**Where:** `Auth.kt:203-213` (`tokenExchange`, legacy `requested_subject` grant); documented as M8 in `api-deviations.md`.

PIN login mints tokens by impersonating the user via Keycloak's legacy token-exchange. The single `KEYCLOAK_CLIENT_SECRET` can therefore issue a valid session for **any** account. A leak of that one secret compromises every user. This is the central security assumption of the whole auth design.

**Recommendation (already partly mitigated):** keep the `token-exchange` realm-role scoping; additionally — store the secret in a real secret manager (not a shared `.env`), rotate it on a schedule, restrict Keycloak's admin/token endpoints to the backend's network only, and consider replacing impersonation with a backend-issued short-lived session token after a successful PIN check (so PIN auth never needs impersonation rights).

---

## 🟡 Medium

### M1. Admin `refundPayment` leaves order and stock inconsistent
**Where:** `ShopStore.kt:998-1011`.

The standalone admin refund sets the payment to `REFUNDED` but does **not** cancel the order nor call `returnOrderStock`. The paired `cancelOrder` path (`ShopStore.kt:770-784`) does both. So refunding through this endpoint leaves an active order with already-decremented inventory and a refunded payment.

**Recommendation:** In the same transaction, transition the order to `CANCELLED` and restore stock (guarding against double-return if the order is already cancelled), or explicitly document that refund must only follow `cancelOrder`.

### M2. Oversized string inputs surface as `500` instead of `400`
**Where:** `createAddress`/`updateAddress` (`ShopStore.kt:853-892`) vs. `AddressesTable` (`Tables.kt:73-82`, `city/street` `varchar(255)`, `house/apartment` `varchar(64)`); `createPin` `deviceName` (`Tables.kt:135`).

These fields are not length-validated in code, so a value exceeding the column limit throws an `ExposedSQLException`, caught by the generic `Throwable` handler and returned as `INTERNAL_ERROR (500)`. Per the contract, validation failures should be `400`.

**Recommendation:** Add explicit length/empty validation for address fields and `deviceName` (mirroring the existing `fullName` 1–255 check in `updateProfile`), returning `VALIDATION_ERROR (400)`.

### M3. `ShopStore` is a 1484-line god-object; manual DI
**Where:** `ShopStore.kt` (entire file); deviation noted for DI in `api-deviations.md`.

The README specifies a layered architecture with Koin and per-domain services (`AuthService`, `CartService`, `OrderService`, …). The implementation collapses auth, catalog, cart, orders, payments, reviews, validation, and caching into one class injected manually into routes. This hurts testability (everything needs the full store) and maintainability.

**Recommendation:** Split by bounded context into service classes and wire them with Koin. This can be incremental — extract `PaymentService`/`OrderService` first, since they hold the most invariants.

### M4. No app-level rate limiting on auth endpoints
**Where:** `Routes.kt:39-48` (`/auth/register`, `/auth/login`, `/auth/refresh`).

PIN login has proper lockout, but password login/register/refresh have no throttling at the app layer; brute-force protection is fully delegated to Keycloak, and in `AUTH_BACKEND=local` mode there is none at all.

**Recommendation:** Add a rate-limit plugin (per-IP + per-account) in front of the auth routes, and verify the Keycloak realm's brute-force detection is enabled.

### M5. `popularProducts` can miss genuinely popular items
**Where:** `ShopStore.kt:483-508`.

Candidates are pre-selected as the top `limit*3` products ordered by the **seed** column `soldLast30Days`, and only then re-ranked by real recent sales. A product with low seed value but high actual recent sales never enters the candidate window and is silently excluded.

**Recommendation:** Rank primarily by the aggregated real sales query (LEFT JOIN so zero-sales products still appear), using the seed value only as a tiebreaker/fallback, then apply `limit`.

### M6. Error `traceId` is not correlatable with logs
**Where:** `Application.kt:246-253` (`respondError` generates a fresh `uuid()` per response) and `Application.kt:216-223` (access log has no trace field).

Every error response carries a random `traceId`, but that id is never written to the access log or the unhandled-error log line, so it cannot be used to locate the request in OpenSearch — defeating its purpose.

**Recommendation:** Generate one trace id per request (e.g. in the `Monitoring` intercept or a `CallId` plugin), attach it to the access-log JSON and the `log.error(...)` call, and reuse it in `respondError`.

---

## 🟢 Low

- **L1. Public `/uploads` + loose avatar-URL binding.** `/uploads/{path...}` is unauthenticated (documented); additionally `updateAvatar` via the JSON `AvatarRequest` accepts any `/uploads/...` path, so a user can set their avatar to another user's file path. Impact is low since uploads are already public, but consider signed/authorized URLs and binding avatar paths to `/uploads/users/{ownUserId}/...`. (`Routes.kt:127-129`, `ShopStore.kt:1473-1481`)
- **L2. LIKE wildcards not escaped in search.** `%` / `_` in `q` are treated as wildcards (`ShopStore.kt:461-466`). Not injection (Exposed parameterizes), just surprising matches. Escape them before interpolation.
- **L3. Inconsistent "inactive product" responses.** `getProduct` → `404`, but `getReviews` → `400 PRODUCT_INACTIVE` (`ShopStore.kt:1046-1048`), and `updateCartItem` with `quantity<=0` throws `PRODUCT_INACTIVE` before the removal branch (`ShopStore.kt:583-588`) so you can't zero-out an inactive item via PATCH (only via DELETE). Align on one behavior.
- **L4. Swagger from CDN + stub spec.** `swaggerUiHtml` loads assets from `cdn.jsdelivr.net` (breaks offline / under CSP), and `openApiSpecJson` lists only paths — no parameters, schemas, or responses (`Application.kt:325-374`). Vendor the assets and flesh out (or generate) the spec.
- **L5. Duplicated seed data.** H2 seeding (`DatabaseFactory.kt:99-170`) and Flyway `V2__seed_data.sql` define catalog data separately and can drift. Consider a single source or a test asserting parity.
- **L6. Shared admin password.** `KEYCLOAK_ADMIN_PASSWORD` is reused for both the Keycloak master admin bootstrap and the realm `admin@shopkmp.local` user (`docker-compose.yml:89,22`, `realm-export.json:105`). Rotating one forces rotating the other; use distinct secrets.
- **L7. Cleanup timer can die silently.** `TokenService`'s cleanup `TimerTask` (`Auth.kt:45-55`) isn't wrapped in `runCatching` (unlike the order/webhook timers), so any throw kills the thread with no recovery.
- **L8. `CORS_ALLOW_ALL` + credentials.** When `CORS_ALLOW_ALL=true`, `anyHost()` is combined with an allowed `Authorization` header (`Application.kt:104-117`). It's opt-in and defaults safe, but document that it must never be enabled in production.
- **L9. Scheduling via raw `Timer` + `runBlocking`.** Expired-order and webhook cleanup use `java.util.Timer` with `runBlocking` on the timer thread (`Application.kt:66-98`). Fine for the demo, but there's no overlap-coalescing, backpressure, or metrics; a coroutine scheduler or quartz-style job would be more resilient/observable.

---

## What was done well (worth keeping)

- Checkout is transactional with deadlock-safe **ordered** product locking (`ShopStore.kt:644-654`) and price snapshots.
- Real JWT verification against JWKS with kid-rotation handling and constant-time signature checks (`Auth.kt:413-504`).
- Argon2id for PINs/passwords, PIN lockout + escalating lock/delete policy, timing-safe comparisons.
- Path-traversal defenses on `/uploads` and `/images` (normalize + `startsWith`), magic-byte image sniffing and streamed size limit on avatar upload.
- Secrets externalized with fail-fast `:?` in compose; realm export has no committed secrets; Keycloak runs `start` (prod) mode over TLS.
- Honest, detailed `docs/api-deviations.md` mapping every deviation from the contract with rationale.

---

*Note: the root `README.md` was treated as the authoritative, read-only specification and was not modified.*
