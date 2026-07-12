package com.example.kursovikkmp.backend

/** Константы приложения: TTL, лимиты и интервалы фоновых задач. */
internal object AppConstants {
    // Время жизни токенов: access — 5 минут, refresh — 30 дней
    const val ACCESS_TOKEN_TTL_SECONDS = 300L
    const val REFRESH_TOKEN_TTL_SECONDS = 2_592_000L

    // TTL кэша дерева категорий
    const val CATEGORY_TREE_TTL_SECONDS = 300L

    // Идемпотентность и вебхуки: срок хранения ключей — сутки,
    // записей о вебхуках — 6 минут, максимальный возраст метки вебхука — 5 минут
    const val IDEMPOTENCY_TTL_SECONDS = 86400L
    const val WEBHOOK_TTL_SECONDS = 360L
    const val WEBHOOK_MAX_AGE_SECONDS = 300L

    // PIN: 5 попыток до блокировки на 5 минут; после 3 блокировок PIN удаляется
    const val PIN_MAX_ATTEMPTS = 5
    const val PIN_LOCKOUT_SECONDS = 300L
    const val PIN_MAX_LOCK_COUNT = 3

    // Интервалы фоновых задач (мс): отмена заказов, очистка вебхуков и ключей идемпотентности
    const val ORDER_EXPIRY_INTERVAL_MS = 60_000L
    const val WEBHOOK_CLEANUP_INTERVAL_MS = 300_000L
    const val IDEMPOTENCY_CLEANUP_INTERVAL_MS = 3_600_000L

    // Число итераций PBKDF2 (проверка паролей старого формата)
    const val PBKDF2_ITERATIONS = 120_000

    // Максимальный размер файла аватара (5 МБ)
    const val AVATAR_MAX_BYTES = 5 * 1024 * 1024

    // Лимиты запросов на IP за окно RATE_WINDOW_SECONDS
    const val LOGIN_LIMIT = 5
    const val REGISTER_LIMIT = 3
    const val REFRESH_LIMIT = 10
    const val PIN_LOGIN_LIMIT = 10
    const val PIN_LIMIT = 10
    const val CHANGE_PASSWORD_LIMIT = 5
    const val RATE_WINDOW_SECONDS = 60L
    // Предельное число счётчиков в памяти (защита от разрастания)
    const val RATE_LIMIT_MAX_BUCKETS = 100_000
}
