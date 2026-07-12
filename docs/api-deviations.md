# API Deviations from Contract

> **Stack-Level Deviation:** OpenSearch is the primary search backend; PostgreSQL FTS (`tsvector` + `websearch_to_tsquery`) is a fallback when OpenSearch is unavailable or returns no results. `CatalogService` syncs the OpenSearch index on product create/update/delete; bulk-index runs at startup. See [Search](#search) section for details.

This document lists known deviations between the API implementation and the contract defined in the root `README.md`.
These are intentional design decisions or trade-offs for the demo environment.

## Auth

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `DELETE /api/v1/auth/pin` | Device is determined by current session/body | Requires `?deviceId=` query parameter | Simplifies client-side device management |
| `DELETE /api/v1/auth/pin/devices/{deviceId}` | Not in contract | Additional endpoint for deleting PIN by device path param | Convenience endpoint for device-specific PIN management |
| `GET /auth/session` | Returns `pinEnabled` unconditionally | Returns `pinEnabled` only when `?deviceId=` is provided | `pinEnabled` is device-specific; requires device context |
| `PUT /users/me` | Profile updates propagate to IdP (Keycloak) | `fullName`/`phone` written only to local `users` table; Keycloak JWT `name`/`given_name` claims and Keycloak profile are not updated | Local DB is the authoritative profile store (read source for all endpoints). Mirroring to Keycloak via admin API is a future improvement. Auto-provisioned users from tokens pick up the DB name, not the stale Keycloak name. |

## Cart

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /cart` | `CartDto.id` and `CartDto.updatedAt` are persisted fields | `id = userId`, `updatedAt = now()` computed on the fly | Cart is not a first-class entity in the current schema; these values are derived from cart items |
| `CartItemDto.priceSnapshot` | Stable snapshot frozen at checkout | Re-set to current product sale price on every add/update | cart `priceSnapshot` intentionally tracks the live product price (discount price if set) on every add/update until checkout freezes it into `order_items.price_snapshot`. The name is retained for schema compatibility; it is not a stable snapshot during cart lifetime. |

## Session

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `POST /auth/logout` | Logs out current session | Revokes the provided refresh token or all user sessions (local mode) | Behavior aligned with token-based auth flow |

## Errors

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /users/me` | 404 `USER_NOT_FOUND` for missing user | 401 `INVALID_TOKEN` | Valid token with missing profile is an auth issue, not a resource issue |
| `POST /auth/pin/login` | 404 `PIN_NOT_SET` for missing device | 401 `INVALID_PIN` | Eliminates oracle: same code for missing and wrong PIN. Client distinguishes: when `details` contains neither `attemptsLeft` nor `lockedUntil`, PIN is treated as not set → client clears `isPinConfigured` and redirects to password login |
| `DELETE /auth/pin` / `PUT /auth/pin` | 404 `PIN_NOT_SET` for missing PIN | 401 `INVALID_PIN` | Consistent with PIN login error codes |

## Webhook

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `POST /payments/webhook` | HMAC signature over body only | Signature over `timestamp:webhookId:body` with `X-Webhook-Timestamp` and `X-Webhook-Id` headers | Adds replay protection (timestamp window, nonce dedup) |
| `POST /payments/webhook` | No signature required in local env | Signature always required | Secret must be configured via `PAYMENT_WEBHOOK_SECRET` |

## Avatar Upload

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `PUT /users/me/avatar` | Original filename in URL | Server-generated UUID filename, path starts with `/` | Prevents path traversal; adds file size (5MB) and content-type validation |
| `GET /uploads/{path...}` | Authorized access only | Ownership enforced: path `userId` must equal token subject (or caller must be admin) | UUID-based filenames provide additional obscurity; path-traversal is correctly prevented (normalize + startsWith check); non-user paths remain public |

## Security Notes

### Token Exchange Impersonation Risk (M8) — TOP OPERATIONAL RISK

PIN authentication uses Keycloak's token exchange with `requested_subject` (legacy impersonation flow). The `shopkmp-backend` service client can issue tokens on behalf of any user. **This is the highest-blast-radius item in the design.**

Implications:

- **If `KEYCLOAK_CLIENT_SECRET` leaks, all user accounts are compromised** — the attacker can impersonate any user via token exchange.
- **Keycloak runs in `start` mode (production) with TLS enabled** (self-signed certificate for demo). The `start-dev` mode is no longer used.
- **Mitigations implemented:**
  - Token-exchange policy in `realm-export.json` scoped to `token-exchange` realm role (not in default roles), preventing unauthorized token exchange by arbitrary authenticated users.
  - **Separate low-privilege exchange client** (`shopkmp-pin-exchange`) used for token exchange instead of the main `shopkmp-backend` client. The main client no longer has token-exchange capability, limiting blast radius.
  - Client secret and admin password are injected from environment variables at import time via `entrypoint.sh` — no hardcoded secrets in the realm export.
  - The entrypoint script grants the `token-exchange` role to the PIN exchange service account after startup (not the main backend client).
  - `.env.example` uses placeholder values; real secrets are in `.env` (gitignored).
  - `docker-compose.yml` uses `:?error` fail-fast for all secrets — the stack refuses to start without them.
  - IP rate-limiting now covers PIN endpoints (see M1/M2: `AuthRateLimiter` + Redis + `X-Forwarded-For`), providing an additional layer against distributed PIN probing.
- **Migration plan for production:**
  - Completed: Upgraded Keycloak to 26.0 and migrated off the legacy impersonation grant to standard token exchange with audience scoping. The `tokenExchange` method now includes the `audience` parameter pointing to the backend client, and the `shopkmp-backend` client's `authorizationServicesEnabled` has been set to `false` (the legacy fine-grained authz policy engine is not needed in Keycloak 24+).
  - Completed (M1-A): Admin tokens (`realm_access.roles` containing `admin`) are excluded from token exchange — the `shopkmp-pin-exchange` client is configured to never issue tokens with admin privileges via exchange, eliminating escalation-to-admin via a stolen client secret. See [Registration](#registration) and [Client Topology](#client-topology) for the authorization flow.
  - **Secret Management — Vault/KMS with 30-day rotation:**
    - Deploy Hashicorp Vault agent as a sidecar container in the `shopkmp` Kubernetes pod. The Vault injector mounts secrets at `/vault/secrets/keycloak` — `entrypoint.sh` sources `KEYCLOAK_CLIENT_SECRET` from the mounted volume instead of `.env`.
    - Configure a Vault KVv2 auto-rotation policy on `secret/keycloak`: rotate every 30 days. The rotation webhook triggers `entrypoint.sh` to re-import the Keycloak realm with the new secret (zero-downtime hot reload).
    - Fallback for non-K8s / cloud deployments: encrypt the secret with an AWS KMS CMK. Store the base64-encoded ciphertext blob in `.env`. `entrypoint.sh` decrypts via `aws kms decrypt --ciphertext-blob` before `sed` substitution. Rotate the KMS data key every 30 days via scheduled Lambda or AWS Config rule.
  - **Audit & Alerting — Keycloak TOKEN_EXCHANGE events → OpenSearch:**
    - Enable Keycloak's built-in event listener (or a custom SPI `EventListenerProvider`) to stream `TOKEN_EXCHANGE` admin events to a dedicated OpenSearch index `keycloak-events-token-exchange`.
    - Build an OpenSearch dashboard panel: exchange requests per user (histogram), top-N exchange source IPs, failed exchange count, exchange by scope/audience.
    - Configure an alert rule: trigger when `COUNT(token_exchange) GROUP BY userId > 10` within a 1-minute sliding window for a single user. Route alerts to the on-call Slack/email channel and to PagerDuty for anomaly escalation.
  - **Remaining operational improvements:**
    - In addition to Vault/KMS auto-rotation, manually rotate the client secret via Keycloak Admin Console on a quarterly basis as defense-in-depth.
    - Replace self-signed TLS certificate with a CA-signed certificate.

### Hardcoded Realm Secrets

- **Fixed**: Client secret (`shopkmp_backend_secret`) and admin password (`admin_secret`) are no longer committed in `docker/keycloak/realm-export.json`. They are injected via `entrypoint.sh` using `sed` substitution from environment variables at import time.
- **`docker-compose.yml`** security-sensitive variables now use `:?error` fail-fast syntax instead of `:-default` fallbacks. The stack will refuse to start if secrets are not provided.
- **Rotated**: The demo secrets previously committed (`shopkmp_backend_secret`, `admin_secret`, `shopkmp_secret`, `keycloak_secret`, `shopkmp_webhook_secret_2026`) are no longer usable defaults. Use `.env.example` as a template and fill in strong secrets.

### JWT Verification Strategy

JWT verification is consolidated on a single verifier: `ktor-server-auth-jwt` with `JwkProviderBuilder` (Keycloak mode). The `authenticate("keycloak-jwt")` block validates token signature, issuer, audience, and expiration before reaching route handlers. The `/uploads/users/**` avatar-serving route is now protected by the same `authenticate("keycloak-jwt")` block, eliminating the previous manual RS256/JWKS verification path. Local-mode `TokenService` retains manual HS256 verification for tests and local development.

### Client Topology

`shopkmp-backend` (confidential, direct access grants, service accounts) is the primary client used by the backend for password-grant login and token exchange audience. `shopkmp-mobile` (public, direct access grants) exists for future mobile-direct flows. `shopkmp-pin-exchange` (confidential) is the low-privilege exchange client. JWT audience validation accepts `shopkmp-backend` as `aud`/`azp`. Admin roles are resolved from the token's `realm_access.roles`/`resource_access` on every request (DB `is_admin` is an audit/cache field only, not used for authorization in Keycloak mode).

## Search

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /products/search` | Full-text search via OpenSearch index | OpenSearch primary with PostgreSQL FTS fallback (`websearch_to_tsquery('russian', ?)` + `ts_rank` relevance ordering) | OpenSearch is the primary search backend; `CatalogService` syncs the OpenSearch index on product create/update/delete; bulk-index runs at startup; PostgreSQL FTS is a fallback when OpenSearch is unavailable or returns no results |

## Enums

| Enum | Contract | Implementation | Reason |
|---|---|---|---|
| `PaymentStatus` | `PENDING, AUTHORIZED, CAPTURED, FAILED, REFUNDED` | Adds `CANCELLED`, `REFUND_PENDING` | `REFUND_PENDING` — промежуточный статус при отмене оплаченного заказа, до подтверждения возврата шлюзом. Переходы: `AUTHORIZED → REFUND_PENDING → REFUNDED`, `CAPTURED → REFUND_PENDING → REFUNDED`. `CANCELLED` — отмена неоплаченного заказа (`PENDING → CANCELLED`) |

При отмене заказа с AUTHORIZED-платежом вызов void/refund шлюза — заглушка; статус сначала переводится в `REFUND_PENDING`, затем по (имитации) подтверждения шлюза — в `REFUNDED`. Холд в реальном шлюзе не снимается. Аналогично для CAPTURED: `CAPTURED → REFUND_PENDING → REFUNDED`.

## Scalability

### Single-Node In-Memory Mechanisms

- **Webhook deduplication** is now backed by the `processed_webhooks` PostgreSQL table (migration V8). Replay protection survives container restarts and works across multiple replicas. TTL cleanup removes entries older than the timestamp window.
- **Local-mode token store** (`TokenService` in `Auth.kt`) remains in-memory, single-node only. For production scaling, use Keycloak (not local-mode) for token management.
- **Rate-limiter** now supports:
  - `X-Forwarded-For` header when behind trusted proxies (configure `TRUSTED_PROXIES` env).
  - Redis-backed counters for multi-replica correctness (configure `REDIS_URL` env).
  - In-memory fallback for local development and tests.
- **For production scaling**: add a distributed cache (Redis) or rely fully on Keycloak for token management; the webhook de-dup and rate-limiter are already DB/Redis-backed.

### Indefinite Stock Reservation

- **Fixed**: A scheduled background task (daemon timer in `Application.kt`) cancels `CREATED` orders older than `ORDER_EXPIRY_MINUTES` (default 15) with `PENDING` payments, returning their stock. Additionally, a separate longer timeout `ORDER_AUTHORIZED_EXPIRY_MINUTES` (default 120) voids `AUTHORIZED` payments and releases stock, preventing indefinite reservation leaks. The cancel path (`cancelExpiredOrders` in `OrderService.kt`) handles both payment states and reuses the existing stock-return logic. Cancelled payments are transitioned to `CANCELLED`.

## Infrastructure

| Aspect | Expected | Actual | Reason |
|---|---|---|---|
| Dockerfile | `docker/backend/Dockerfile` (multi-stage, shadowJar, JDK 21) | `docker/backend/Dockerfile` (installDist, JDK 21 base image) | Docker images use JDK 21; bytecode target and toolchain are JVM 21 |
| JDK target | JDK 21 (LTS) | JVM 21 bytecode target, JDK 21 Docker image | Matching spec: jvmTarget and toolchain bumped to 21 |
| Keycloak port | README: http://localhost:8180 | Actual: https://localhost:8443 only (--http-enabled=false) | TLS-only for security; HTTP disabled in production start mode |
| Fluent Bit log path | README: /var/log/app/app.log | Actual: /var/log/shopkmp/shopkmp.access.log | Path aligned between docker-compose (ACCESS_LOG_PATH) and fluent-bit.conf (Path) |
| Redis service | README: not listed in services | Actual: redis:7-alpine in docker-compose for rate-limiter backend | Rate-limiter uses Redis with in-memory fallback; REDIS_URL optional |
| Rate-limiter | README: not described | Actual: AuthRateLimiter with Redis + X-Forwarded-For for trusted proxies | See Security Notes / Scalability sections |

### iOS Base URL Configuration

iOS resolves the server base URL from `Info.plist` key `BackendServerURL` = `$(BACKEND_SERVER_URL)`, defined in the target build settings (`project.pbxproj` — Debug: `http://127.0.0.1:8080`, Release: `https://api.shopkmp.example.com`), mirroring Android `BuildConfig.SERVER_URL`. Cleartext is allowed for local networking via `NSAllowsLocalNetworking`. Kotlin code falls back to `http://127.0.0.1:8080` when the Info.plist key is missing or blank.

## Stack Deviations

These are conscious simplifications of the backend technology stack relative to the ТЗ (root `README.md`, section "Технологический стек backend"). They reduce complexity for the demo scope, do not affect API contract conformance, and can be incrementally addressed in future iterations.

| Component | Expected (ТЗ) | Actual | Reason |
|---|---|---|---|
| Package structure | Domain-split `ru.shopkmp/{plugins,auth,users,catalog,cart,orders,payments,reviews,db,...}` | Flat single package `com.example.kursovikkmp.backend` (23 source files) | Simplifies demo structure; `OrderService`/`PaymentService` already extracted from `ShopStore` god-object — further domain split is a maintainability TODO |
| DI | Koin | Manual injection (`Application.kt` wires services directly into routes) | Simplifies wiring for demo scope; Koin can be added after modularization |
| OpenAPI | Gradle plugin code generation from Ktor routes | Static `openapi.json` from resources + Swagger UI at `/swagger` | Swagger UI serves the spec; full code generation via Ktor Gradle plugin can be adopted later |

## Backend Stack

| Component | Expected | Actual | Reason |
|---|---|---|---|
| Ktor | 3.5 | 3.5.0 | Updated to Ktor 3.5.0 |
| Monitoring | Micrometer metrics | `/health` (liveness) + `/health/ready` (readiness with DB ping); full Micrometer metrics require Prometheus/Grafana stack |
| Logging | logstash-logback-encoder | Custom `AccessLog` (JSON lines to file) + `AdminAuditLog` (admin action journal) | Functional equivalent; logstash-logback-encoder can be added without changing log format |
| Testcontainers | PostgreSQL + Flyway integration tests | H2 in-memory (primary) + Testcontainers PostgreSQL (smoke, requires Docker) | H2 covers fast unit tests with FK constraints via Exposed `reference()`; PostgresIntegrationTest covers the critical checkout flow on real PostgreSQL with Flyway migrations; Docker must be available to run Postgres tests |

## Keycloak Realm Configuration

| Aspect | Expected | Actual | Reason |
|---|---|---|---|
| Token-exchange policy | Restricted to prevent impersonation | Restricted to `token-exchange` realm role (not in default roles); role auto-granted to backend service account at startup via entrypoint | Prevents arbitrary authenticated users from performing token exchange; entrypoint assigns role to service account after import |
| Client secret | From environment variable | Injected at import time via `entrypoint.sh` `sed` substitution | No hardcoded secrets in committed realm export; `${KEYCLOAK_CLIENT_SECRET}` placeholder replaced at runtime |
| Keycloak mode | Production `start` with TLS | `start` mode with self-signed TLS certificate | `start-dev` replaced with production `start`; self-signed cert suitable for demo |

## Products

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /products/popular` | Sorted by actual sales in last 30 days | Sorted by total sales from completed/paid orders in the last 30 days, with fallback to seed `sold_last_30_days` for products with no orders | Uses SQL aggregation with a bound timestamp parameter for the 30-day cutoff, ensuring H2/PostgreSQL portability |
| `POST /orders/{id}/status` | Not in contract | Admin-only endpoint for fulfillment simulation | Allows moving orders through `PAID → ASSEMBLING → DELIVERING → COMPLETED`, unblocking the review flow; see Order Lifecycle below |

### Order Lifecycle

- **Fixed**: Admin endpoint `POST /api/v1/orders/{id}/status` allows transitioning orders through the full lifecycle (`PAID → ASSEMBLING → DELIVERING → COMPLETED`). This unblocks the `/reviews` API — users can now leave reviews after reaching `COMPLETED`.
- Status transitions are validated with a strict state machine (only the forward path `PAID → ASSEMBLING → DELIVERING → COMPLETED` is allowed).

### Product Rating Nullability

- **Fixed**: `rating` field in `ProductDto` and `ProductSummaryDto` is now nullable (`Double?`). When a product has no reviews, `rating` is `null` instead of `0.0`. Clients should show "no rating yet" when `rating` is `null` or `reviewsCount == 0`.
- Database migration V9 makes the `products.rating` column nullable and removes the default value.

## PIN Rules

| Rule | Contract | Implementation | Reason |
|---|---|---|---|
| PIN must not be user's date of birth | Validated on PIN set | Not validated | User profile has no date-of-birth field; adding it requires schema, UI, and GDPR considerations beyond demo scope. Intentionally deferred. |
| PIN must not be a simple pattern | Not specified | Rejects repeated 2-digit patterns (`1212`, `1010`), repeated block patterns (`123123`), ascending/descending sequences (`1234`, `9876`), and all-same-digit PINs (`1111`), in addition to the explicit blacklist | Prevents obvious low-entropy patterns; stricter than the original `trivialPins` blacklist alone |

## Password Policy

| Rule | Contract | Implementation | Reason |
|---|---|---|---|
| Reject weak passwords | Weak passwords rejected (400) | Length ≥ 8, requires both letters and digits, blocks common passwords | Strengthened from min-length-only to complexity + common-password blacklist; Keycloak realm policy governs in Keycloak mode |

## Registration

| Aspect | Contract | Implementation | Reason |
|---|---|---|---|
| Email verification | Email should be verified | `emailVerified: false` on Keycloak user creation | Users must verify email separately. |
| Admin privilege | Derived from Keycloak realm/client roles only; `ADMIN_EMAILS` acts as a one-time bootstrap (first admin-email registrant gets admin only if no admin exists in DB), not an ongoing privilege source. | Admin authorization is now read from the JWT token's `realm_access.roles` / `resource_access` on every request (Routes.kt `requireAdmin`, Application.kt uploads route). DB `is_admin` is an audit/cache field only in Keycloak mode. Local mode uses DB `is_admin` as before. |
| Full name | Given + family name | Split into `firstName` / `lastName` | `fullName` is split by last word into surname, rest into given name |

## Naming

| Aspect | Expected | Actual | Reason |
|---|---|---|---|
| Project name | ShopKMP / `ru.shopkmp` | `rootProject.name = "KursovikKMP"`, package `com.example.kursovikkmp` | Cosmetic brand divergence accepted for academic project context; no functional impact |

## Idempotency

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `POST /orders` | No idempotency protection | Accepts `Idempotency-Key` header; replays return the original result | Prevents duplicate orders from client retries after timeouts |
| `POST /cart/items` | No idempotency protection | Accepts `Idempotency-Key` header; replays return the original cart state | Prevents duplicate cart writes from client retries |

Idempotency keys are persisted in the `idempotency_keys` table (Flyway V13, 24h TTL auto-cleanup). The primary key is scoped to `(key, user_id, endpoint)`, so the same `Idempotency-Key` value can be reused by different users or endpoints without collision. The global unique index on `key` (V15) was removed in V17 — idempotency is now properly scoped by user and endpoint.

## Avatar Access Control

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /uploads/users/**` | Authorized access only | Ownership enforced: path `userId` must equal token subject (or caller must be admin) | Closes cross-user read vulnerability; UUID obscurity was insufficient |

## Next Steps (Explicit)

The following items are deferred improvements documented for spec reviewer awareness:

- **Keycloak 26.0 upgrade**: Completed. The compose stack now uses `quay.io/keycloak/keycloak:26.0` with standard audience-scoped token exchange. The legacy fine-grained authorization policy on `shopkmp-backend` has been removed. Remaining operational TODOs: move secrets to a real secret manager (Vault/KMS), replace the self-signed TLS cert with a CA-signed cert, and implement automated secret rotation.
- **Secret manager (Vault/KMS)**: `KEYCLOAK_*_SECRET` values are injected via `.env` / `:?error` fail-fast. Before production deployment, migrate to Hashicorp Vault or cloud KMS with automated rotation.
- **CA-signed TLS cert**: Self-signed cert is suitable for demo only. Replace with CA-signed certificate for production.
- **Ktor OpenAPI Gradle-plugin generation**: The static OpenAPI spec at `/openapi.json` and Swagger UI at `/swagger` have been completed to cover all registered routes. Auto-generation via the Ktor plugin can be adopted later.
- **Micrometer metrics**: Only `/health` endpoint is implemented. Full metrics require Prometheus/Grafana stack.
- **Logstash-logback-encoder**: Custom `AccessLog` (JSON lines) and `AdminAuditLog` serve the same purpose. The logstash-logback-encoder can be added without changing the log format.
- **Koin DI on backend**: Manual DI is sufficient for the demo scope. Koin adoption is a future improvement once further domain modularization is complete.
- **SQL parameterization**: All hand-built SQL strings (`searchProducts`, `popularProducts`) use Exposed bound parameters (`exec(sql, args)`) including the timestamp parameter in `popularProducts`. Injection surface eliminated.
- **Registration ID reconciliation**: `register` now reads the real Keycloak user ID from the `Location` header after creation, using it for the local profile insert. The client-supplied ID is not trusted.
- **PostgreSQL test coverage**: `PostgresIntegrationTest` covers the critical checkout flow. Expanding to auth/search/orders/payments/reviews flows on real PostgreSQL + Flyway in CI remains a future improvement (see Testcontainers row in Backend Stack).
- **Android release build**: Uses HTTPS (`https://api.shopkmp.example.com`) with `<debug-overrides>` in `network_security_config.xml` to permit cleartext HTTP only for debug builds targeting `10.0.2.2`/`localhost`/`127.0.0.1`. The URL placeholder must be updated before release.
- **MockImages**: Runtime product image generation via `java.awt` is demo-only. For production, pre-generate static placeholder assets and serve them via `respondFile` instead of the on-demand `MockImages.productPng` renderer. The Dockerfile installs `fontconfig`/`ttf-dejavu` for AWT support; this dependency can be removed when switching to static assets.

## Notes

- README cannot be modified per project constraints; this document serves as the official deviations log.
- `README1.md` (stale duplicate of the spec) has been removed. The root `README.md` is the sole authoritative specification. Added `README1.md` to `.gitignore` for defense-in-depth.
- `.DS_Store` is gitignored (see `.gitignore`); macOS artifacts are not tracked by git. Local `.DS_Store` files are removed before packaging.
