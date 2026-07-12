package com.example.kursovikkmp.backend

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Асинхронный audit-лог административных действий (JSON Lines).
 * Записи попадают в очередь и пишутся фоновым потоком пачками, не блокируя запрос.
 * Если путь (ADMIN_AUDIT_LOG_PATH) не задан, лог выключен;
 * при переполнении очереди записи отбрасываются с предупреждением.
 */
internal class AdminAuditLog(path: String?) {
    private val logger = LoggerFactory.getLogger(AdminAuditLog::class.java)
    private val path: Path? = path?.let(Path::of)
    private val logQueue = java.util.concurrent.LinkedBlockingQueue<String>(10_000)
    private val writerThread: Thread?
    @Volatile private var running = true

    init {
        writerThread = if (path != null) {
            Thread({
                while (running) {
                    val entries = mutableListOf<String>()
                    val head = logQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (head != null) entries.add(head) else continue
                    logQueue.drainTo(entries, 99)
                    flushEntries(entries)
                }
                val remaining = mutableListOf<String>()
                logQueue.drainTo(remaining)
                if (remaining.isNotEmpty()) flushEntries(remaining)
            }, "AdminAuditLog-writer").apply { isDaemon = true; start() }
        } else {
            null
        }
    }

    /** Останавливает фоновый поток, дописав накопившиеся записи. */
    fun close() {
        running = false
        try { writerThread?.join(5000) } catch (_: InterruptedException) { }
    }

    /** Ставит в очередь запись о действии администратора (кто, что, над чем, traceId). */
    fun write(action: String, userId: String, resourceType: String, resourceId: String, details: String? = null, traceId: String) {
        if (path == null || writerThread == null) return
        val timestamp = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString()
        val entry = buildJsonObject {
            put("time", timestamp)
            put("action", action)
            put("userId", userId)
            put("resourceType", resourceType)
            put("resourceId", resourceId)
            if (details != null) put("details", details)
            put("traceId", traceId)
        }.toString() + "\n"
        if (!logQueue.offer(entry)) {
            logger.warn("AdminAuditLog queue full, dropping entry")
        }
    }

    private fun flushEntries(entries: List<String>) {
        val target = path ?: return
        runCatching {
            target.parent?.let { parent ->
                if (!Files.exists(parent)) {
                    Files.createDirectories(parent)
                }
            }
            Files.writeString(
                target,
                entries.joinToString(""),
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        }.onFailure { error ->
            logger.error("Failed to write admin audit log to $target: ${error.message}", error)
        }
    }
}

/**
 * Асинхронный access-лог HTTP-запросов (JSON Lines): метод, URI, статус,
 * длительность, User-Agent и traceId. Устроен аналогично [AdminAuditLog]:
 * очередь + фоновый поток; выключен, если ACCESS_LOG_PATH не задан.
 */
internal class AccessLog(path: String?) {
    private val logger = LoggerFactory.getLogger(AccessLog::class.java)
    private val path: Path? = path?.let(Path::of)
    private val logQueue = java.util.concurrent.LinkedBlockingQueue<String>(10_000)
    private val writerThread: Thread?
    @Volatile private var running = true

    init {
        writerThread = if (path != null) {
            Thread({
                while (running) {
                    val entries = mutableListOf<String>()
                    val head = logQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (head != null) entries.add(head) else continue
                    logQueue.drainTo(entries, 99)
                    flushEntries(entries)
                }
                val remaining = mutableListOf<String>()
                logQueue.drainTo(remaining)
                if (remaining.isNotEmpty()) flushEntries(remaining)
            }, "AccessLog-writer").apply { isDaemon = true; start() }
        } else {
            null
        }
    }

    fun close() {
        running = false
        try { writerThread?.join(5000) } catch (_: InterruptedException) { }
    }

    fun write(method: String, uri: String, status: Int, durationMs: Long, userAgent: String?, traceId: String? = null) {
        if (path == null || writerThread == null) return
        val timestamp = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString()
        val entry = buildJsonObject {
            put("time", timestamp)
            put("method", method)
            put("uri", uri)
            put("status", status)
            put("durationMs", durationMs)
            put("userAgent", userAgent.orEmpty())
            if (traceId != null) put("traceId", traceId)
        }.toString() + "\n"
        if (!logQueue.offer(entry)) {
            logger.warn("AccessLog queue full, dropping entry")
        }
    }

    private fun flushEntries(entries: List<String>) {
        val target = path ?: return
        runCatching {
            target.parent?.let { parent ->
                if (!Files.exists(parent)) {
                    Files.createDirectories(parent)
                }
            }
            Files.writeString(
                target,
                entries.joinToString(""),
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        }.onFailure { error ->
            logger.error("Failed to write access log to $target: ${error.message}", error)
        }
    }
}
