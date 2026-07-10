package com.example.kursovikkmp.network.api.request

import com.example.kursovikkmp.network.ApiErrorWrapper
import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.api.ApiRoute
import com.example.kursovikkmp.network.auth.RefreshRequest
import com.example.kursovikkmp.network.auth.TokenResponse
import com.example.kursovikkmp.remoteresult.RemoteResult
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.post
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.errors.IOException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal class RequestExecutor(
    httpClient: HttpClient,
    private val json: Json,
    private val backendSession: BackendSession,
) {
    private val client = httpClient
    // M11: Mutex сериализует refresh — параллельные 401 ждут одного refresh,
    // а не запускают второй с уже использованным refresh-токеном.
    private val refreshMutex = Mutex()
    private var lastRefreshResult: Boolean = false
    private var lastRefreshMark: TimeMark? = null
    private val refreshCooldownMs = 5000L

    suspend inline fun <reified T> execute(
        method: HttpMethod,
        path: String,
        body: Any? = null,
        queryParams: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        requiresAuth: Boolean = false,
        allowRefresh: Boolean = true,
    ): RemoteResult<T> {
        return try {
            var response = sendRequest(method, path, body, queryParams, headers, requiresAuth)
            if (response.status.value == 401 && requiresAuth && allowRefresh && refreshTokens()) {
                response = sendRequest(method, path, body, queryParams, headers, requiresAuth)
            }

            when {
                response.status.isSuccess() && T::class == Unit::class ->
                    RemoteResult.Success(Unit as T)
                response.status.isSuccess() ->
                    RemoteResult.Success(response.body())
                response.status.value == 401 && parseErrorCode(response.bodyAsText()) == "INVALID_PIN" ->
                    parseServerError(response)
                response.status.value == 423 && parseErrorCode(response.bodyAsText()) == "PIN_LOCKED" ->
                    parseServerError(response)
                response.status.value == 401 ->
                    RemoteResult.Error.ServerSignError
                else ->
                    parseServerError(response)
            }
        } catch (_: HttpRequestTimeoutException) {
            RemoteResult.Error.TimeoutError
        } catch (_: SerializationException) {
            RemoteResult.Error.SerializationError
        } catch (_: IOException) {
            RemoteResult.Error.NetworkError
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (error: Throwable) {
            RemoteResult.Error.ServerError(code = -1, message = error.message.orEmpty())
        }
    }

    // M6: парсит серверную ошибку с errorCode и details (attemptsLeft, lockedUntil, items).
    private suspend fun parseServerError(response: HttpResponse): RemoteResult.Error.ServerError {
        val body = response.bodyAsText()
        val parsed = runCatching { json.decodeFromString<ApiErrorWrapper>(body).error }.getOrNull()
        return RemoteResult.Error.ServerError(
            code = response.status.value,
            message = parsed?.message ?: parseErrorMessage(body),
            errorCode = parsed?.code,
            details = parsed?.details,
        )
    }

    private fun parseErrorCode(body: String): String? =
        runCatching { json.decodeFromString<ApiErrorWrapper>(body).error?.code }.getOrNull()

    suspend fun sendRequest(
        method: HttpMethod,
        path: String,
        body: Any?,
        queryParams: Map<String, String>,
        headers: Map<String, String>,
        requiresAuth: Boolean,
    ): HttpResponse =
        client.request(path) {
            this.method = method
            queryParams.forEach { (key, value) -> parameter(key, value) }
            headers.forEach { (key, value) -> header(key, value) }
            if (requiresAuth && backendSession.accessToken.isNotBlank()) {
                header(HttpHeaders.Authorization, "Bearer ${backendSession.accessToken}")
            }
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    internal fun parseErrorMessage(rawBody: String): String {
        if (rawBody.isBlank()) {
            return "Unknown server error"
        }

        return runCatching {
            json.decodeFromString<ApiErrorWrapper>(rawBody).error?.message
        }.getOrNull().orEmpty().ifBlank { rawBody }
    }

    // M11: Сериализованный refresh через Mutex — предотвращает гонку при параллельных 401.
    suspend fun refreshTokens(): Boolean = refreshMutex.withLock {
        val refreshToken = backendSession.refreshToken
        if (refreshToken.isBlank()) {
            backendSession.clearTokens()
            return@withLock false
        }

        // Если недавний refresh уже успешен — не повторяем, токен обновлён.
        val elapsed = lastRefreshMark?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE
        if (lastRefreshResult && elapsed < refreshCooldownMs) {
            return@withLock true
        }

        runCatching {
            val response = client.post("${ApiRoute.AUTH}/refresh") {
                contentType(ContentType.Application.Json)
                setBody(RefreshRequest(refreshToken))
            }
            if (!response.status.isSuccess()) {
                val shouldClear = response.status.value == 401
                if (shouldClear) backendSession.clearTokens()
                lastRefreshResult = false
                lastRefreshMark = TimeSource.Monotonic.markNow()
                return@runCatching false
            }
            val tokens = response.body<TokenResponse>()
            backendSession.saveTokens(
                userId = tokens.userId,
                accessToken = tokens.accessToken,
                refreshToken = tokens.refreshToken,
            )
            lastRefreshResult = true
            lastRefreshMark = TimeSource.Monotonic.markNow()
            true
        }.getOrElse { e ->
            if (e is kotlin.coroutines.cancellation.CancellationException) {
                throw e
            }
            // Clear tokens only on confirmed server-side auth refusal (HTTP 401 with invalid_token).
            // Network, parsing, and unexpected errors should not destroy the session.
            when (e) {
                is IOException -> { /* network error, tokens remain valid */ }
                is SerializationException -> { /* parse error, tokens remain valid */ }
                else -> { /* unexpected error, preserve tokens to avoid losing session */ }
            }
            lastRefreshResult = false
            lastRefreshMark = TimeSource.Monotonic.markNow()
            false
        }
    }
}
