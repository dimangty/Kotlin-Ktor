# Code Review — ShopKMP

Review of the `HomeWork/` project against the contract defined in the root `README.md`
(and the alternate `README1.md`). Findings are grouped by severity: **High**, **Medium**, **Low**.
Each finding has a concrete recommendation.

> Note: the project ships an honest `docs/api-deviations.md` that already documents many
> trade-offs. Where a finding is already logged there, it is marked **(documented)** — this
> does not remove the issue, but it does reflect that the author is aware of it.

---

## Overall assessment

This is a mature, well-structured KMP implementation that faithfully covers the MVP scenarios
and the full REST contract (auth/PIN, users, catalog, cart, orders, addresses, payments, reviews).
The backend business logic is transactional, the client has a real token-refresh pipeline, and the
infra (PostgreSQL + Keycloak + OpenSearch + Fluent Bit + docker-compose) matches the architecture
doc. The main risks are in **security configuration** (shipped default secrets, Keycloak dev mode /
token-exchange impersonation) and a few **functional dead-ends** (order lifecycle never completes,
so reviews are unreachable; stock can be reserved forever).

### Notable strengths (worth keeping)
- **Secure client token storage** — Android `EncryptedSharedPreferences` (AES-256) and iOS
  `KeychainSettings`, exactly as the README requires
  (`core/settings/src/androidMain/.../Di.settings.android.kt`, `.../iosMain/.../Di.settings.ios.kt`).
- **Robust client refresh** — `RequestExecutor` serialises concurrent 401s through a `Mutex` with a
  cooldown, avoiding refresh-token races (`core/network/.../request/RequestExecutor.kt`).
- **Webhook hardening beyond spec** — HMAC over `timestamp:webhookId:body`, timestamp window and
  nonce de-duplication (`Routes.kt:349`).
- **Path-traversal prevention** on `/uploads` and `/images` (normalize + `startsWith`), plus avatar
  content-type/magic-byte and size validation (`Application.kt:126`, `Routes.kt:96`).
- **Anti-oracle error mapping** — user-not-found → `INVALID_CREDENTIALS`, missing/wrong PIN →
  `INVALID_PIN`, so endpoints don't leak account/device existence.
- **Admin role is taken from the verified token, never a client header** (`Routes.kt:333`).
- **Consistent error envelope** with `traceId` matching the contract (`Models.kt:18`).
- **Sound order transaction** — `forUpdate()` row locks on products, price snapshots, stock return
  on cancel (`ShopStore.kt:616`, `:725`), PIN lockout logic matching the spec (5 attempts → lock,
  3 locks → delete, `ShopStore.kt:297`).
- Flyway migrations with a proper `VARCHAR → timestamptz` migration (V7) and an H2 fallback for fast
  tests.

---

## 🔴 High

### H1. Working default secrets are shipped in the repo
`docker-compose.yml` provides *functional* fallback values for every secret, so
`docker compose up` runs a fully working stack with publicly-known credentials even when `.env`
is absent:

- `KEYCLOAK_CLIENT_SECRET:-shopkmp_backend_secret` (`docker-compose.yml:20`)
- `KEYCLOAK_ADMIN_PASSWORD:-admin_secret` (`:22`)
- `PAYMENT_WEBHOOK_SECRET:-shopkmp_webhook_secret_2026` (`:25`)
- `POSTGRES_PASSWORD:-shopkmp_secret` (`:16`), `KEYCLOAK_DB_PASSWORD:-keycloak_secret` (`:69`)

The same client secret and an admin password are also **hard-coded** in
`docker/keycloak/realm-export.json:15` (`"secret": "shopkmp_backend_secret"`) and `:102`
(`"value": "admin_secret"`). **(documented** in `api-deviations.md`, but still shipped as usable
defaults.)

**Recommendation:** remove the inline `:-default` fallbacks for anything security-sensitive so the
stack **fails fast** if `.env` is missing, and inject the realm client secret via
`${KEYCLOAK_CLIENT_SECRET}` / `$(env)` at import time rather than committing it. Rotate the committed
secret. This is the single highest-leverage fix.

### H2. Keycloak dev mode + legacy token-exchange impersonation
PIN login mints tokens for an arbitrary user via `grant_type=token-exchange` with
`requested_subject` (`Auth.kt:143`), i.e. the backend service client can impersonate **any**
account. Keycloak also runs `start-dev` with `--features=token-exchange` and TLS disabled
(`docker-compose.yml:84-87`). **(documented as M8.)**

Combined with H1, a leaked/known client secret ⇒ full account takeover of every user.

**Recommendation:** for anything beyond the demo — run Keycloak in `start` mode with TLS; scope the
token-exchange policy to the single backend service account (not the broad
`default-roles-shopkmp`); prefer standard token exchange over the impersonation flow. At minimum,
treat H1 as a hard prerequisite before this stack is exposed anywhere non-local.

---

## 🟡 Medium

### M1. Order lifecycle dead-ends ⇒ reviews are unreachable
Orders can only reach `PAID` (via the payment webhook, `ShopStore.kt:897`) or `CANCELLED`. There is
**no endpoint or job** to advance `ASSEMBLING → DELIVERING → COMPLETED` (the contract status flow in
README §5). But `createReview` requires an order in `COMPLETED` status, otherwise `PURCHASE_REQUIRED`
(`ShopStore.kt:965-975`). Net effect: in a running system **no user can ever leave a review**, even
though Review is entity #8 in the contract and the full `/reviews` API is implemented.

**Recommendation:** add an admin/status-transition endpoint (or a simple fulfillment simulation) to
move orders through to `COMPLETED`, or — for demo scope — relax the review gate to accept `PAID`
orders. Document whichever you choose.

### M2. Indefinite stock reservation on unpaid orders
`createOrder` decrements `stock` at status `CREATED` (`ShopStore.kt:646`). If the order is never
paid, that stock is held **forever** — there is no expiry/cleanup. **(documented.)** Over time an
abandoned checkout permanently removes sellable inventory.

**Recommendation:** add a scheduled task that cancels `CREATED` orders older than N minutes and
returns their stock (the cancel path already restores stock, `ShopStore.kt:746`), or reserve stock
only at `PAID`.

### M3. `popularProducts` does a full in-memory scan; 30-day window missing
`popularProducts` loads **all** active products into memory and sorts them in Kotlin
(`ShopStore.kt:476-497`), and the "sales in the last 30 days" window from the contract is not
applied (falls back to a static `sold_last_30_days` seed column). **(documented.)** Fine for 5 seed
products, but O(n) on catalog size.

**Recommendation:** push the aggregation + ordering + `LIMIT` into SQL, joined against
`order_items` with a `created_at >= now() - interval '30 days'` filter (the V7 timestamptz migration
already makes this possible).

### M4. Single-node in-memory state won't survive scaling/restart
Webhook de-duplication (`processedWebhookIds`, `Routes.kt:384`) and the local-mode `TokenService`
(`Auth.kt:29`) live in process memory. On restart, replay protection resets; with 2+ replicas,
de-dup and local tokens simply don't work across nodes. **(documented.)**

**Recommendation:** back webhook de-dup with a `processed_webhooks` table (TTL cleanup) and rely on
Keycloak for tokens in any multi-instance deployment.

### M5. Contract deviations that clients could depend on
Several documented behaviours diverge from the README contract clients are written against:
- `POST /auth/pin/login`, `PUT/DELETE /auth/pin`: `404 PIN_NOT_SET` → `401 INVALID_PIN`.
- `GET /users/me`: `404 USER_NOT_FOUND` → `401 INVALID_TOKEN`.
- `DELETE /auth/pin` now **requires** a `?deviceId=` query param.
- `search` uses PostgreSQL `LIKE '%q%'` instead of OpenSearch full-text (`ShopStore.kt:454`).

Each has a defensible rationale (anti-oracle, simplicity), and the README can't be edited per the
task constraint. The concern is contract drift, not correctness.

**Recommendation:** keep `docs/api-deviations.md` as the source of truth (good), and make sure the
KMP client's error handling matches the *actual* codes (it already special-cases `INVALID_PIN`, so
this is largely covered). Consider an API version bump if the contract ever becomes external.

### M6. Stack/version deviations from the specified tech
README pins **Ktor 3.5 / JDK 21 / Koin on backend / OpenAPI+Swagger / Micrometer /
logstash-logback-encoder / Testcontainers-first**. Implementation uses **Ktor 3.4.1 / JDK 17 /
manual `ShopStore` wiring / no generated OpenAPI / `/health` only / a custom `AccessLog` / H2-first
tests**. All **(documented.)**

**Recommendation:** these are acceptable for the assignment, but if the grade weighs "matches the
declared stack", the cheapest wins are: bump Ktor to 3.5, and add the OpenAPI Gradle plugin +
Swagger UI (the contract is already fully specified, so generation is mostly mechanical).

---

## 🟢 Low

### L1. `README1.md` is a stale duplicate of the spec
It repeats most of `README.md` but with an **older** MVP (only 3 audience segments, no
session-recovery / "app stub" wording) and can mislead a reader about which document is
authoritative.

**Recommendation:** delete it, or add a header noting it is a historical draft superseded by
`README.md`.

### L2. Repository hygiene
Multiple `.DS_Store` files are tracked across the tree, and `backend/uploads/users/**/*.png`
runtime artifacts exist in the working copy (they are correctly `.gitignore`d, so not committed, but
they clutter the checkout).

**Recommendation:** add `.DS_Store` to `.gitignore` and remove the tracked ones; the `uploads/`
rule is already correct.

### L3. Minimal password policy in local mode
`validatePassword` only enforces length ≥ 8 (`ShopStore.kt:1288`); the README implies rejecting
"weak" passwords. In Keycloak mode the realm policy governs, but the local fallback is lenient.

**Recommendation:** add basic complexity/common-password checks, or note that password strength is
delegated to Keycloak.

### L4. Registration side-effects
`createKeycloakUser` sets `emailVerified: true` and maps the full name to `firstName` only
(`Auth.kt:216-234`). Verification is bypassed and any surname is folded into the first-name field.

**Recommendation:** for realism, leave `emailVerified` false (or gate it), and split
`fullName` into given/family names.

### L5. `/uploads/{path...}` is publicly served
Avatar files are served without auth (`Application.kt:126`); UUID filenames are the only protection.
**(documented.)** Path traversal is correctly prevented.

**Recommendation:** acceptable for demo; for production use authorized access or signed URLs.

### L6. `recalculateRating` resets to `0.0` when the last review is deleted
`ShopStore.kt:1062` — a product that had a rating drops to `0.0` (not the seed value) once its only
review is removed, which can look like a "0-star" product.

**Recommendation:** display "no rating yet" on the client when `reviewsCount == 0`, or keep rating
`null` semantics instead of `0.0`.

---

## Severity summary

| # | Severity | Area | One-liner |
|---|----------|------|-----------|
| H1 | High | Secrets | Working default secrets in compose + committed realm secret |
| H2 | High | Auth | Keycloak dev mode + token-exchange impersonation |
| M1 | Medium | Orders/Reviews | Orders never reach `COMPLETED` ⇒ reviews unreachable |
| M2 | Medium | Inventory | Unpaid orders reserve stock indefinitely |
| M3 | Medium | Catalog | `popularProducts` full in-memory scan; no 30-day window |
| M4 | Medium | Scaling | In-memory webhook de-dup / token store, single-node only |
| M5 | Medium | Contract | Documented error-code / endpoint deviations |
| M6 | Medium | Stack | Ktor/JDK/Koin/OpenAPI/metrics deviate from declared stack |
| L1 | Low | Docs | `README1.md` stale duplicate |
| L2 | Low | Hygiene | Tracked `.DS_Store`, local `uploads/` artifacts |
| L3 | Low | Security | Minimal local password policy |
| L4 | Low | Auth | `emailVerified:true`, name → firstName only |
| L5 | Low | Files | Public `/uploads` serving |
| L6 | Low | UX | Rating resets to 0.0 after last review deleted |

**Suggested order of work:** H1 → H2 (security config) → M1/M2 (functional dead-ends) → M3/M4
(scaling) → the rest as polish.
