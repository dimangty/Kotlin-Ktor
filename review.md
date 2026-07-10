# Code Review — ShopKMP (KursovikKMP)

**Scope:** Kotlin Multiplatform client (`composeApp`, `core/*`, `feature/*`) + Ktor/Exposed backend (`backend/`) + infrastructure (`docker-compose.yml`, `docker/`), reviewed against the contract in the root `README.md`.

**Overall:** This is a strong, mature project. The backend is well-layered (services extracted from a god-object, transactional stock/order logic, `forUpdate` locking with deterministic lock ordering to avoid deadlocks, idempotency keys, DB-backed webhook dedup, HMAC webhook signatures with replay protection, rate limiting, path-traversal guards, Argon2 hashing). The client follows a clean MVVM + Clean Architecture split with encrypted token storage (EncryptedSharedPreferences on Android, Keychain on iOS). Notably, `docs/api-deviations.md` already documents almost every intentional gap vs. the README — that is excellent engineering hygiene, and findings already covered there are **not** repeated below.

The items below are genuine issues **not** covered by the deviations log.

---

## 🔴 High

### H1 — `RequestExecutor.execute` swallows `CancellationException`
**File:** `core/network/src/commonMain/.../api/request/RequestExecutor.kt:79`

The final `catch (error: Throwable)` catches `kotlinx.coroutines.CancellationException` and converts it into `RemoteResult.Error.ServerError(code = -1)`. This breaks structured concurrency: when a `ViewModel`/screen scope is cancelled (navigation away, config change), the in-flight request's cancellation is turned into a normal error result instead of propagating. Downstream this can surface phantom error toasts, fire effects after the screen is gone, or leave collectors thinking the call "failed" rather than "was cancelled." Because every authenticated call flows through this method, the impact is app-wide.

**Recommendation:** Re-throw cancellation before the generic catch:
```kotlin
} catch (e: kotlin.coroutines.cancellation.CancellationException) {
    throw e
} catch (error: Throwable) {
    RemoteResult.Error.ServerError(code = -1, message = error.message.orEmpty())
}
```

---

## 🟠 Medium

### M1 — `createOrder` can return a 201 for an order that was rolled back
**File:** `backend/.../OrderService.kt:146-160`

On an `ExposedSQLException` with SQL state `23505`, the code rolls back to the savepoint (undoing the order/items/payment inserts), re-queries the idempotency cache, and if nothing is found returns `fallbackOrderDto!!`. That DTO describes the order that was just rolled back, so the client receives `201 Created` with an order that does not exist in the database. The intended race (concurrent same-key request) resolves via the cache lookup; the fallback path only triggers on a `23505` from a *different* constraint, where returning the stale DTO is incorrect.

**Recommendation:** In the fallback branch, only return when the cached row is present; otherwise re-throw the original exception (or wrap it as a `500`). Never return `fallbackOrderDto` for a rolled-back transaction.

### M2 — Rate limiter fails open on Redis errors
**File:** `backend/.../Application.kt:470-483` (`redisAllow`)

`runCatching { ... }.getOrElse { true }` means any Redis error (timeout, connection drop) causes the request to be **allowed**. During a Redis blip, the documented brute-force protection on `/auth/login`, `/auth/pin/login`, etc. is silently disabled, and it doesn't fall back to the in-memory limiter that already exists in the class.

**Recommendation:** On Redis failure, fall back to the in-memory bucket path instead of unconditionally allowing, or fail closed for the most sensitive endpoints (login/PIN). At minimum, log the failure so the gap is observable.

### M3 — `restoreSession` cannot tell "offline" from "logged out"
**File:** `feature/auth/auth-data/.../AuthServiceImpl.kt:32-52`

Any `RemoteResult.Error` from `getSession` (including `NetworkError`/`TimeoutError`) collapses to `return false`. `RequestExecutor` correctly preserves tokens on non-401 errors, but the app still treats a transient startup network failure as "no session" and routes the user to the login screen despite valid stored tokens.

**Recommendation:** Branch on the error type — for `NetworkError`/`TimeoutError`, keep the saved session and allow a retry / offline entry; only force re-login on a confirmed auth failure (`ServerSignError` / cleared tokens).

### M4 — No automated tests for the shared/client modules
**Files:** only `backend/src/test/...` (3 files); `feature/home/home-data/src/commonTest` is empty.

All tests live on the backend. The MVVM layer, `MainContainerMappers`/`PresentationExtensions`, `RemoteResultMapper`, and — most importantly — `RequestExecutor`'s refresh-mutex/cooldown logic (H1, 401→refresh→retry) have zero coverage. These are exactly the areas where regressions are easy to introduce and hard to catch by hand.

**Recommendation:** Add `commonTest` unit tests with a mocked Ktor `MockEngine` for `RequestExecutor` (401 retry, single-flight refresh, token clearing) and plain unit tests for the state mappers and `RemoteResultMapper`.

---

## 🟡 Low

### L1 — Duplicated auth/admin helpers across services
**Files:** `backend/.../ShopStore.kt:312-333` and `backend/.../UserService.kt:325-337`

`requireUser`, `requireConfiguredAuthBackend`, `isAdminEmail`, and `anyAdminExistsInDb` are copy-pasted in both classes. Divergence risk over time.
**Recommendation:** Extract into a shared helper (top-level functions or a small `AuthSupport` object) and reuse.

### L2 — `Application.kt` is a 1030-line "god file"
**File:** `backend/.../Application.kt`

It mixes server wiring, the rate limiter, two async file loggers, runtime AWT image generation (`MockImages`), and a ~300-line embedded OpenAPI JSON + Swagger HTML string.
**Recommendation:** Move `openApiSpecJson`/`swaggerUiHtml` to `resources/` and serve via the classloader; split `AuthRateLimiter`, `AccessLog`/`AdminAuditLog`, and `MockImages` into their own files.

### L3 — `validatePin` still accepts weak patterned PINs
**File:** `backend/.../ShopStore.kt:552-560`

The check requires 4–6 digits, `toSet().size > 1`, and a not-in-`trivialPins` blacklist. This still accepts obvious patterns like `1212`, `1122`, `1010`, `123123`. (Note: the "not date of birth" rule is already documented as deferred in `api-deviations.md`.)
**Recommendation:** Reject repeated 2-digit patterns and low-entropy sequences, not just an exact blacklist.

### L4 — Keycloak-mode profile edits are not propagated to Keycloak
**File:** `backend/.../UserService.kt:117-141`

`updateProfile` writes `fullName`/`phone` only to the local `users` table. In Keycloak mode the JWT `name`/`given_name` claims and Keycloak's own profile go stale (and a fresh user auto-provisioned from a token would pick up the old name). The app stays internally consistent because the DB is the read source, but the two stores drift.
**Recommendation:** Either mirror name changes to Keycloak via the admin API, or explicitly document (like the other rows in `api-deviations.md`) that the local DB is the authoritative profile store.

### L5 — Dead logging config in the HTTP client
**File:** `core/network/src/androidMain/.../ApiHttpClient.android.kt:31-38`

A `Logging` plugin with a `println` logger is installed but `level = LogLevel.NONE`, so it never emits. Either wire it to a real level for debug builds (guarded so tokens aren't logged) or drop the block.

---

## ✅ Strengths worth calling out

- **Transactional integrity:** order creation locks product rows in a deterministic (sorted) order, validates stock, snapshots prices, and clears the cart atomically; cancel/refund paths reuse a single stock-return routine with guarded status transitions.
- **Security posture:** Argon2 for passwords & PINs, constant-time comparisons (`MessageDigest.isEqual`), HMAC webhook signatures with timestamp window + nonce dedup, path-traversal guards on image/upload routes, per-owner authorization checks, secrets injected via `:?error` fail-fast in compose.
- **Resilience:** background sweepers for expired orders/webhooks/idempotency keys, single-flight token refresh via `Mutex` with a cooldown, readiness probe with DB ping.
- **Documentation discipline:** `docs/api-deviations.md` transparently logs every contract deviation with rationale — this is above the bar for a course project.

---

*Reviewer note: `README.md` was not modified, per project constraint. All deviations already listed in `docs/api-deviations.md` were treated as accepted and intentionally excluded from the findings above.*
