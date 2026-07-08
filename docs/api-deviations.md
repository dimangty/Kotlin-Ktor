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

## Security Notes

### Token Exchange Impersonation Risk (M8)

PIN authentication uses Keycloak's token exchange with `requested_subject` (legacy impersonation flow). The `shopkmp-backend` service client can issue tokens on behalf of any user. Implications:

- **If `KEYCLOAK_CLIENT_SECRET` leaks, all user accounts are compromised** — the attacker can impersonate any user via token exchange.
- **Keycloak runs in `start-dev` mode** (not production), which skips TLS and relaxed security checks.
- **Mitigations:**
  - Restrict token-exchange policies in Keycloak Admin Console: `Clients → shopkmp-backend → Permissions → token-exchange` — limit which users/clients can be exchanged for.
  - Keep `KEYCLOAK_CLIENT_SECRET` as a real secret (see `.env.example`; `.env` is gitignored).
  - For production, switch Keycloak from `start-dev` to `start` with TLS certificates.
  - Rotate the hardcoded client secret in `docker/keycloak/realm-export.json` after initial import.

### Hardcoded Realm Secrets

- Keycloak client secret in `docker/keycloak/realm-export.json` (line 15: `"secret": "shopkmp_backend_secret"`) and admin password attribute (line 102: `"value": "admin_secret"`) are hardcoded. For production, rotate post-import via Keycloak Admin Console (`Clients → shopkmp-backend → Credentials → Regenerate Secret`) and update `.env` `KEYCLOAK_CLIENT_SECRET`.

## Search

| Endpoint | Contract | Implementation | Reason |
|---|---|---|---|
| `GET /products/search` | Full-text search via OpenSearch index | `LIKE '%q%'` on `name`/`description` in PostgreSQL | MVP-acceptable; OpenSearch is used for access logs only; full OpenSearch search integration is beyond the current demo scope |

## Notes

- README cannot be modified per project constraints; this document serves as the official deviations log.
