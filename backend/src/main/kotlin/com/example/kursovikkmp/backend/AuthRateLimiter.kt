package com.example.kursovikkmp.backend

import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.uri
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import org.apache.commons.pool2.impl.GenericObjectPoolConfig
import redis.clients.jedis.Jedis
import redis.clients.jedis.JedisPool
import java.net.URI

/**
 * Ограничитель частоты запросов к auth-эндпоинтам по IP клиента
 * (фиксированное окно, лимиты — в [AppConstants]).
 * При заданном REDIS_URL счётчики хранятся в Redis и работают на все реплики;
 * иначе — в памяти процесса (лимиты действуют только в рамках одного инстанса).
 */
internal class AuthRateLimiter {
    private val logger = LoggerFactory.getLogger(AuthRateLimiter::class.java)
    /** Окно счётчика: число обращений и момент сброса. */
    private data class Window(val hits: Int, val resetAt: Long)

    private val buckets = ConcurrentHashMap<String, Window>()
    private val loginLimit = AppConstants.LOGIN_LIMIT
    private val registerLimit = AppConstants.REGISTER_LIMIT
    private val refreshLimit = AppConstants.REFRESH_LIMIT
    private val pinLoginLimit = AppConstants.PIN_LOGIN_LIMIT
    private val pinLimit = AppConstants.PIN_LIMIT
    private val changePasswordLimit = AppConstants.CHANGE_PASSWORD_LIMIT
    private val windowSeconds = AppConstants.RATE_WINDOW_SECONDS
    private val maxBuckets = AppConstants.RATE_LIMIT_MAX_BUCKETS

    private val trustedProxies: Set<String> =
        (System.getProperty("TRUSTED_PROXIES")?.takeIf { it.isNotBlank() }
            ?: System.getenv("TRUSTED_PROXIES"))
        ?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }?.toSet() ?: emptySet()

    private val redisUrl: String? =
        System.getProperty("REDIS_URL")?.takeIf { it.isNotBlank() }
            ?: System.getenv("REDIS_URL")?.takeIf { it.isNotBlank() }

    private val redisPool: JedisPool? = runCatching {
        val url = redisUrl ?: return@runCatching null
        val cfg = GenericObjectPoolConfig<Jedis>()
        cfg.maxTotal = 50
        JedisPool(cfg, URI.create(url))
    }.getOrNull()

    init {
        if (redisPool == null) {
            logger.warn("REDIS_URL is not set; AuthRateLimiter falls back to in-memory per-instance buckets. Rate limits are NOT enforced across replicas. Set REDIS_URL for distributed rate limiting.")
        }
        Thread({
            while (true) {
                try {
                    Thread.sleep(60_000)
                    sweepExpired()
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) { }
            }
        }, "AuthRateLimiter-sweeper").apply { isDaemon = true; start() }
    }

    /** Удаляет истёкшие окна; при переполнении вытесняет самые старые (ограничение памяти). */
    private fun sweepExpired() {
        val now = System.currentTimeMillis()
        val iterator = buckets.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.resetAt <= now) {
                iterator.remove()
            }
        }
        if (buckets.size > maxBuckets) {
            val entries = buckets.entries.toList().sortedBy { it.value.resetAt }
            val toRemove = entries.take((buckets.size - maxBuckets).coerceAtLeast(1))
            toRemove.forEach { buckets.remove(it.key) }
        }
    }

    /**
     * Определяет IP клиента. Заголовок X-Forwarded-For учитывается только
     * от доверенных прокси (TRUSTED_PROXIES) — иначе лимит можно было бы
     * обойти подделкой заголовка.
     */
    private fun clientIp(call: ApplicationCall): String {
        val remote = call.request.local.remoteAddress
        if (trustedProxies.isNotEmpty() && remote in trustedProxies) {
            val forwarded = call.request.headers["X-Forwarded-For"]
                ?.split(",")?.map { it.trim() }?.reversed()
                ?.firstOrNull { it.isNotBlank() && it !in trustedProxies }
            if (forwarded != null && runCatching { InetAddress.getByName(forwarded) }.isSuccess) {
                return forwarded
            }
        }
        return remote
    }

    /** Возвращает true, если запрос укладывается в лимит своего эндпоинта; иначе false (HTTP 429). */
    fun allow(call: ApplicationCall): Boolean {
        val ip = clientIp(call)
        val path = call.request.uri.removePrefix("/api/v1")
        val key = when {
            path.startsWith("/auth/register") -> "reg:$ip"
            path.startsWith("/auth/login") -> "login:$ip"
            path.startsWith("/auth/refresh") -> "refresh:$ip"
            path.startsWith("/auth/pin/devices") -> return true
            path.startsWith("/auth/pin/login") -> "pinlogin:$ip"
            path.startsWith("/auth/pin") -> "pin:$ip"
            path.startsWith("/users/me/change-password") -> "changepw:$ip"
            else -> return true
        }
        val limit = when {
            path.startsWith("/auth/register") -> registerLimit
            path.startsWith("/auth/login") -> loginLimit
            path.startsWith("/auth/refresh") -> refreshLimit
            path.startsWith("/auth/pin/devices") -> return true
            path.startsWith("/auth/pin/login") -> pinLoginLimit
            path.startsWith("/auth/pin") -> pinLimit
            path.startsWith("/users/me/change-password") -> changePasswordLimit
            else -> return true
        }
        val redis = redisPool
        if (redis != null) {
            return redisAllow(redis, key, limit)
        }
        return inMemoryAllow(key, limit)
    }

    private fun inMemoryAllow(key: String, limit: Int): Boolean {
        val now = System.currentTimeMillis()
        val window = buckets.compute(key) { _, existing ->
            if (existing == null || now > existing.resetAt) {
                Window(1, now + windowSeconds * 1000)
            } else {
                Window(existing.hits + 1, existing.resetAt)
            }
        }
        return window!!.hits <= limit
    }

    /** Атомарный INCR+EXPIRE через Lua-скрипт; при сбое Redis — откат на счётчики в памяти. */
    private fun redisAllow(pool: JedisPool, key: String, limit: Int): Boolean {
        return runCatching {
            pool.resource.use { jedis ->
                val script = """
                    local count = redis.call('INCR', KEYS[1])
                    if count == 1 then
                        redis.call('EXPIRE', KEYS[1], ARGV[1])
                    end
                    if count <= tonumber(ARGV[2]) then return 1 else return 0 end
                """.trimIndent()
                (jedis.eval(script, 1, "rl:$key", windowSeconds.toString(), limit.toString()) as Long) == 1L
            }
        }.onFailure { e ->
            logger.warn("Redis rate-limit check failed for key=$key, falling back to in-memory: ${e.message}", e)
        }.getOrElse {
            inMemoryAllow(key, limit)
        }
    }
}
