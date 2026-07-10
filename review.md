# Code Review — ShopKMP (HomeWork)

**Reviewed:** Kotlin Multiplatform client (Compose) + Ktor 3.5 backend, Docker/Keycloak/OpenSearch/Fluent Bit infra.
**Spec source:** root `README.md` (authoritative contract — **not modified**, per constraint).
**Deviation log reviewed:** `docs/api-deviations.md`.

## Overall impression

This is a strong, unusually complete submission. The backend implements essentially the full API contract (auth, PIN with server-side lockout, catalog, cart, orders, payments with signed webhooks, reviews, addresses, admin fulfilment), with real transactional integrity (`forUpdate()` row locks, deterministic lock ordering to avoid deadlocks, idempotency keys, webhook replay protection). Secrets are externalized, the client uses encrypted storage (Keychain / EncryptedSharedPreferences), cleartext HTTP is blocked in release builds, and there is a genuine test suite (H2 unit + Testcontainers Postgres) plus a candid `api-deviations.md`. The findings below are refinements, not signs of a broken project.

Severity legend: **High** = security / correctness / contract risk that should be fixed; **Medium** = real defect or notable maintainability/robustness issue; **Low** = polish / hygiene.

---

## 🔴 High

### H1. Admin privilege is granted from an *unverified* email (`ADMIN_EMAILS`)
`ShopStore` grants `isAdmin` when `isAdminEmail(email)` is true — in `register`, and again in `userByAccessToken` (`principal.roles.contains("admin") || isAdminEmail(existing.email)`). Registration creates the Keycloak user with `emailVerified: false`, and in `AUTH_BACKEND=local` mode there is no verification at all. So admin rights can be obtained by whoever registers first with an email listed in `ADMIN_EMAILS` (`admin@shopkmp.local` in `docker-compose.yml`), independent of any Keycloak role.

**Recommendation:** Derive admin authority **only** from a verified source — Keycloak realm/client roles (`principal.roles`). Drop the email-based grant, or gate it behind `emailVerified == true` **and** treat `ADMIN_EMAILS` strictly as a one-time bootstrap that is disabled once a real admin exists. At minimum, require email verification before any privilege is attached to an account.

### H2. Large, partly-inaccurate divergence between the README contract and the implementation
The README (the grading contract) specifies `ru.shopkmp` domain-split modules, Koin DI on the backend, `shadowJar` fat-jar, OpenSearch-backed product search, Keycloak on `:8180`, Micrometer metrics, and logstash-logback-encoder. The implementation uses a flat `com.example.kursovikkmp.backend` package, manual DI, `installDist`, PostgreSQL `LIKE`/`tsvector` search, Keycloak TLS on `:8443`, `/health` only, and a custom JSON access log. These are honestly catalogued in `docs/api-deviations.md` — good practice — but that doc itself contains claims that are **no longer true**: it states "README1.md … has been removed" and that macOS artifacts are untracked, yet `README1.md` and `.DS_Store` are still present in the working tree.

**Recommendation:** Since you cannot edit `README.md`, keep `api-deviations.md` as the single source of truth but make it *accurate* — reconcile the "removed"/"fixed" claims with the actual tree (delete the stale `README1.md` and `.DS_Store`, or correct the wording). For grading, be prepared to justify each contract deviation explicitly; the count is high.

### H3. Two independent JWT verification paths (defense-in-depth turns into maintenance risk)
Protected `/api/v1` routes verify tokens via Ktor's `ktor-server-auth-jwt` (`JwkProviderBuilder`), while `KeycloakAuthBackend.verifyJwt` **re-implements** RS256/JWKS validation by hand (used for `/uploads/**` avatar serving and `userByAccessToken`). Hand-rolled JWT verification is exactly the kind of code where a subtle omission (alg confusion, missing `aud`/`iss`/`exp`/`nbf` check) becomes a full auth bypass. The current implementation looks correct, but maintaining two verifiers doubles the risk surface.

**Recommendation:** Consolidate on a single, well-tested verifier. Reuse the Ktor JWT plugin (or the `jwks-rsa` provider) for the upload path too, rather than a bespoke `Signature`/`RSAPublicKeySpec` routine, and delete the duplicate.

---

## 🟠 Medium

### M1. Full-text search discards relevance ranking
In `ShopStore.searchProducts`, the `tsvector` path computes `tsRankIds` ordered by `ts_rank(...) DESC`, but then feeds those ids into an Exposed query that re-orders by `ProductsTable.rating DESC`. The relevance order is thrown away, so "search" returns the highest-rated matching products, not the most relevant ones. Pagination over a 200-id cap further muddies this.

**Recommendation:** Preserve the ts_rank order (e.g. re-sort the fetched rows by the rank index, as `popularProducts` already does with `sortOrder`), or push the price filter + pagination into the ranked SQL query itself.

### M2. `popularProducts` interpolates an ISO-8601 instant into a raw SQL `TIMESTAMP` literal
`popularProducts` builds `... o.created_at >= TIMESTAMP '$tsLiteral'` where `tsLiteral = Instant.toString()` (e.g. `2026-06-10T12:00:00.000Z`). Comparing a `timestamptz` column against a `TIMESTAMP`-without-tz literal that carries a `Z` offset is fragile: the offset is dropped and the 30-day window silently shifts by the server's timezone; behaviour also differs between H2 and PostgreSQL. The `LIMIT` is correctly bound as a parameter — the timestamp should be too.

**Recommendation:** Bind the cutoff as a proper `timestamptz` parameter (`exec(sql, args = listOf(...))`) instead of string interpolation, matching the pattern already used for `limit` and `searchProducts`.

### M3. Compensating Keycloak calls swallow failures silently
`register`'s rollback path (`runCatching { kc.deleteKeycloakUser(...) }`), plus `deleteKeycloakUser`, `logoutAllSessions`, and `userEnabled`, discard errors via `runCatching{}.getOrNull()`. If a local-DB insert fails *and* the compensating Keycloak delete also fails, an orphaned Keycloak user is left with no trace.

**Recommendation:** Log every swallowed failure (with the user id) at WARN/ERROR so orphans are discoverable, and consider a reconciliation job. Silent `getOrNull()` on a security/identity mutation hides real incidents.

### M4. Hand-built JSON strings for the Keycloak Admin API and audit logs
`createKeycloakUser` assembles the user JSON via string interpolation with a manual `json()` escaper; `AdminAuditLog`/`AccessLog` do the same for log lines. The escaper covers `\`, `"`, `\n`, `\r` but this is a fragile pattern for a security-sensitive request body sent to the Keycloak Admin API.

**Recommendation:** Build these payloads with `kotlinx.serialization` (`buildJsonObject { ... }`, already imported in `Auth.kt`) instead of concatenation. Removes an entire class of escaping bugs.

### M5. `ShopStore` remains a ~1,140-line god-object
Order/Cart/Payment logic was extracted (good), but `ShopStore` still owns auth, users, categories, products, search, reviews, addresses, session, webhook plumbing, and a category-tree cache. This hurts testability and navigation.

**Recommendation:** Continue the split into `UserService`, `CatalogService`/`SearchService`, `ReviewService`, `AddressService`, mirroring the README's domain packages. This also moves you toward the contract's module structure (see H2).

### M6. Test/config coupling through global `System.getProperty`/`setProperty`
Behaviour is toggled via `shopkmp.test`, `shopkmp.auth.backend`, `shopkmp.admin.emails`, `PAYMENT_WEBHOOK_SECRET` system properties that tests set and clear. This is global mutable state: tests cannot run in parallel safely, and a missed `clearProperty` in a failing test can leak into the next.

**Recommendation:** Thread configuration through an injected config object (or Ktor `ApplicationConfig`) instead of process-global properties; reserve env/system props for the real entrypoint.

---

## 🟡 Low

### L1. Dead / duplicated code
- `ShopStore.paymentWebhook(...)` (legacy, passes `"deprecated-legacy-nonce"`), plus `markWebhookProcessed` / `removeWebhookNonce`, appear unused now that the route calls `paymentWebhookAtomic`.
- The static OpenAPI spec in `Application.kt` defines `CartDto` and `CartItemDto` **twice** (the later definitions silently override the earlier ones).

**Recommendation:** Delete the superseded webhook helpers and the duplicate schema blocks.

### L2. Stale local artifacts in the tree
`README1.md` and `.DS_Store` are present (gitignored, but on disk) despite `api-deviations.md` claiming they were removed.

**Recommendation:** Remove them so the repo matches its own documentation.

### L3. Log writer threads have no graceful shutdown
`AccessLog` / `AdminAuditLog` use daemon `while(true)` writer threads draining a bounded queue. On shutdown the daemon threads are killed and any queued entries are lost.

**Recommendation:** Register a shutdown hook (or use the Ktor `ApplicationStopping` event) to drain the queue before exit.

### L4. `PATCH /cart/items/{id}` with `quantity:0` requires the product to still exist
`updateCartItem` loads the product (`... ?: 404 PRODUCT_NOT_FOUND`) before deleting the line, so a cart line for a since-deleted product cannot be removed via PATCH-to-zero (only via `DELETE`, which correctly does not require existence).

**Recommendation:** Skip the product lookup when `quantity <= 0`, since that branch only deletes.

### L5. Magic numbers scattered across the code
TTLs, rate limits, lockout thresholds, cache windows, and expiry intervals are inline literals (`5`, `300`, `2_592_000L`, `86400L`, …).

**Recommendation:** Centralize into a config/constants object for discoverability and easier tuning.

### L6. Runtime image generation in a backend
`MockImages` renders product PNGs with `java.awt` on demand (nicely handled — the Dockerfile even installs `fontconfig`/`ttf-dejavu`). Fine for a demo, but unusual for a service and adds an AWT dependency to the request path.

**Recommendation:** Pre-generate/serve static placeholder assets; keep AWT out of the hot path. (Acceptable to leave for the demo.)

---

## What was done well (worth keeping)

- **Concurrency & integrity:** `forUpdate()` locks, deterministic product-lock ordering in `createOrder`, DB-backed idempotency keys, HMAC + timestamp + nonce webhook replay protection, atomic PIN lockout with escalating lock counts.
- **Security posture:** externalized secrets with `:?` fail-fast in compose, placeholder-only realm export, encrypted client token storage, avatar path-traversal + content-type + size validation, admin role read from token (not client header), IP rate limiting with Redis backend option.
- **Honesty & docs:** `api-deviations.md` proactively documents contract gaps and their rationale — exactly the right instinct (just keep it accurate; see H2).
- **Tests:** meaningful end-to-end flows (register → PIN → cart → order → pay → webhook → review), negative cases, and a real Postgres integration test.

---

*Note: `README.md` was treated as read-only and was not modified during this review.*
