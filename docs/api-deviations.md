# API Deviations from Contract

This document lists known deviations between the API implementation and the contract defined in the root `README.md`.
These are intentional design decisions or trade-offs for the demo environment.

## Auth

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `DELETE /api/v1/auth/pin` | Device is determined by current session/body | Requires `?deviceId=` query parameter | Simplifies client-side device management |
| `GET /auth/session` | Returns `pinEnabled` unconditionally | Returns `pinEnabled` only when `?deviceId=` is provided | `pinEnabled` is device-specific; requires device context |

## Cart

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /cart` | `CartDto.id` and `CartDto.updatedAt` are persisted fields | `id = userId`, `updatedAt = now()` computed on the fly | Cart is not a first-class entity in the current schema; these values are derived from cart items |

## Session

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `POST /auth/logout` | Logs out current session | Revokes the provided refresh token or all user sessions (local mode) | Behavior aligned with token-based auth flow |

## Errors

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /users/me` | 404 `USER_NOT_FOUND` for missing user | 401 `INVALID_TOKEN` | Valid token with missing profile is an auth issue, not a resource issue |
| `POST /auth/pin/login` | 404 `PIN_NOT_SET` for missing device | 401 `INVALID_PIN` | Eliminates oracle: same code for missing and wrong PIN |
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
| `GET /uploads/{path...}` | Authorized access only | Public (no auth required) | UUID-based filenames serve as weak protection; production should use authorized endpoints or signed URLs; path-traversal is correctly prevented (normalize + startsWith check) |

## Security Notes

### Token Exchange Impersonation Risk (M8)

PIN authentication uses Keycloak's token exchange with `requested_subject` (legacy impersonation flow). The `shopkmp-backend` service client can issue tokens on behalf of any user. Implications:

- **If `KEYCLOAK_CLIENT_SECRET` leaks, all user accounts are compromised** — the attacker can impersonate any user via token exchange.
- **Keycloak runs in `start-dev` mode** (not production), which skips TLS and relaxed security checks.
- **Mitigations implemented:**
  - Token-exchange policy in `realm-export.json` restricted to `default-roles-shopkmp` realm role (requires authentication to exchange).
  - `.env.example` uses placeholder values instead of demo secrets; real secrets are in `.env` (gitignored).
  - **Additional mitigations for production:**
    - Keep `KEYCLOAK_CLIENT_SECRET` as a real secret (see `.env.example`; `.env` is gitignored).
    - For production, switch Keycloak from `start-dev` to `start` with TLS certificates.
    - Rotate the hardcoded client secret in `docker/keycloak/realm-export.json` after initial import.

### Hardcoded Realm Secrets

- Keycloak client secret in `docker/keycloak/realm-export.json` (line 15: `"secret": "shopkmp_backend_secret"`) and admin password attribute (line 102: `"value": "admin_secret"`) are hardcoded. For production, rotate post-import via Keycloak Admin Console (`Clients → shopkmp-backend → Credentials → Regenerate Secret`) and update `.env` `KEYCLOAK_CLIENT_SECRET`.

## Search

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /products/search` | Full-text search via OpenSearch index | `LIKE '%q%'` on `name`/`description` in PostgreSQL | MVP-acceptable; OpenSearch is used for access logs only; full OpenSearch search integration is beyond the current demo scope |

## Enums

| Enum | Contract | Implementation | Reason |
|---|---|---|---|
| `PaymentStatus` | `PENDING, AUTHORIZED, CAPTURED, FAILED, REFUNDED` | Adds `CANCELLED` | Represents cancellation of unpaid orders (`PENDING → CANCELLED` on order cancel) |

## Scalability

### Single-Node In-Memory Mechanisms

- **Webhook deduplication** (`processedWebhookIds` ConcurrentHashMap in `Routes.kt`) and **local-mode token store** (`TokenService` in `Auth.kt`) are in-memory, single-node only. On container restart, replay protection for webhooks resets (mitigated by the 5-minute timestamp window). With 2+ replicas, deduplication does not work across nodes.
- **For production scaling**: replace with a `processed_webhooks` PostgreSQL table with TTL cleanup, and use Keycloak (not local-mode `TokenService`) for token management.

### Indefinite Stock Reservation

- **Unpaid `CREATED` orders** hold stock indefinitely. There is no background job to auto-cancel expired `CREATED` orders and return reserved stock. A production setup should implement a scheduled task (e.g., cancel `CREATED` orders older than N minutes with stock return) or a TTL-based cleanup.

## Infrastructure

| Aspect | Expected | Actual | Reason |
|---|---|---|---|
| Dockerfile | `docker/backend/Dockerfile` (multi-stage, shadowJar, JDK 21) | `docker/backend/Dockerfile` (installDist, JDK 17) | installDist produces smaller runtime; JDK 17 is LTS and sufficient; shadowJar not needed |
| JDK target | JDK 21 (LTS) | JVM 17 | JDK 17 is the current LTS used across all modules; bumping to 21 requires toolchain + Dockerfile changes |

## Backend Stack

| Component | Expected | Actual | Reason |
|---|---|---|---|
| Ktor | 3.5 | 3.4.1 | 3.4.1 is the latest stable at implementation time; 3.5 bump requires full regression across client + server |
| DI (Koin) | Koin on backend | Manual `ShopStore` injection into routes | Simplifies wiring for demo scope; Koin can be added after modularization (L5) |
| OpenAPI / Swagger | Gradle plugin generation | Not implemented | Manual API docs and deviations doc are sufficient for demo; openapi-generator can be added |
| Monitoring | Micrometer metrics | `/health` endpoint only | Health endpoint covers basic availability; full metrics require Prometheus/Grafana stack |
| Logging | logstash-logback-encoder | Custom `AccessLog` (JSON lines to file) | Functional equivalent; logstash-logback-encoder can be added without changing log format |
| Testcontainers | PostgreSQL + Flyway integration tests | H2 in-memory (primary) + Testcontainers PostgreSQL (smoke, requires Docker) | H2 covers fast unit tests with FK constraints via Exposed `reference()`; PostgresIntegrationTest covers the critical checkout flow on real PostgreSQL with Flyway migrations; Docker must be available to run Postgres tests |

## Keycloak Realm Configuration

| Aspect | Expected | Actual | Reason |
|---|---|---|---|
| Token-exchange policy | Restricted to prevent impersonation | Restricted to `default-roles-shopkmp` realm role (all authenticated users) | Policy is scoped in `realm-export.json`; prevents anonymous token exchange while allowing PIN login flow; further restriction to specific users requires manual Keycloak Admin Console configuration |
| Client secret | From environment variable | Hardcoded in `realm-export.json` | Secret must be rotated post-import via Keycloak Admin Console; `.env` provides runtime override; `.env.example` uses placeholders |

## Products

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /products/popular` | Sorted by actual sales in last 30 days | Sorted by total sales from completed/paid orders, with fallback to seed `sold_last_30_days` for products with no orders | Computes from `order_items` for PAID/COMPLETED orders; 30-day time window not yet implemented (requires timestamptz migration — V7 complete, window logic deferred) |

## PIN Rules

| Rule | Contract | Implementation | Reason |
|---|---|---|---|
| PIN must not be user's date of birth | Validated on PIN set | Not validated | User profile has no date-of-birth field; adding it requires schema, UI, and GDPR considerations beyond demo scope |

## Notes

- README cannot be modified per project constraints; this document serves as the official deviations log.
