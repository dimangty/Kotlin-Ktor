package com.example.kursovikkmp.backend

internal object AppConstants {
    // Auth TTLs
    const val ACCESS_TOKEN_TTL_SECONDS = 300L
    const val REFRESH_TOKEN_TTL_SECONDS = 2_592_000L

    // Category tree cache
    const val CATEGORY_TREE_TTL_SECONDS = 300L

    // Idempotency & webhook
    const val IDEMPOTENCY_TTL_SECONDS = 86400L
    const val WEBHOOK_TTL_SECONDS = 360L
    const val WEBHOOK_MAX_AGE_SECONDS = 300L

    // PIN
    const val PIN_MAX_ATTEMPTS = 5
    const val PIN_LOCKOUT_SECONDS = 300L
    const val PIN_MAX_LOCK_COUNT = 3

    // Background task intervals
    const val ORDER_EXPIRY_INTERVAL_MS = 60_000L
    const val WEBHOOK_CLEANUP_INTERVAL_MS = 300_000L
    const val IDEMPOTENCY_CLEANUP_INTERVAL_MS = 3_600_000L

    // PBKDF2
    const val PBKDF2_ITERATIONS = 120_000

    // Avatar
    const val AVATAR_MAX_BYTES = 5 * 1024 * 1024

    // Rate limiter
    const val LOGIN_LIMIT = 5
    const val REGISTER_LIMIT = 3
    const val REFRESH_LIMIT = 10
    const val PIN_LOGIN_LIMIT = 10
    const val PIN_LIMIT = 10
    const val CHANGE_PASSWORD_LIMIT = 5
    const val RATE_WINDOW_SECONDS = 60L
    const val RATE_LIMIT_MAX_BUCKETS = 100_000
}
