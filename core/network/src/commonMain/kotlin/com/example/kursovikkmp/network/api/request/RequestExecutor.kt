package com.example.kursovikkmp.network.api.request

import com.example.kursovikkmp.network.ApiErrorWrapper
import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.api.ApiHttpClient
import com.example.kursovikkmp.network.api.ApiRoute
import com.example.kursovikkmp.network.auth.RefreshRequest
import com.example.kursovikkmp.network.auth.TokenResponse
import com.example.kursovikkmp.remoteresult.RemoteResult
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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal class RequestExecutor(
    private val apiHttpClient: ApiHttpClient,
    private val json: Json,
    private val backendSession: BackendSession,
) {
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
                response.status.value == 401 ->
                    RemoteResult.Error.ServerSignError
                else ->
                    RemoteResult.Error.ServerError(
                        code = response.status.value,
                        message = parseErrorMessage(response.bodyAsText()),
                    )
            }
        } catch (_: HttpRequestTimeoutException) {
            RemoteResult.Error.TimeoutError
        } catch (_: SerializationException) {
            RemoteResult.Error.SerializationError
        } catch (_: IOException) {
            RemoteResult.Error.NetworkError
        } catch (error: Throwable) {
            RemoteResult.Error.ServerError(code = -1, message = error.message.orEmpty())
        }
    }

    suspend fun sendRequest(
        method: HttpMethod,
        path: String,
        body: Any?,
        queryParams: Map<String, String>,
        headers: Map<String, String>,
        requiresAuth: Boolean,
    ): HttpResponse =
        apiHttpClient.client.request(path) {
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

    fun parseErrorMessage(rawBody: String): String {
        if (rawBody.isBlank()) {
            return "Unknown server error"
        }

        return runCatching {
            json.decodeFromString<ApiErrorWrapper>(rawBody).error?.message
        }.getOrNull().orEmpty().ifBlank { rawBody }
    }

    suspend fun refreshTokens(): Boolean {
        val refreshToken = backendSession.refreshToken
        if (refreshToken.isBlank()) {
            backendSession.clearTokens()
            return false
        }

        return runCatching {
            val response = apiHttpClient.client.post("${ApiRoute.AUTH}/refresh") {
                contentType(ContentType.Application.Json)
                setBody(RefreshRequest(refreshToken))
            }
            if (!response.status.isSuccess()) {
                backendSession.clearTokens()
                return false
            }
            val tokens = response.body<TokenResponse>()
            backendSession.saveTokens(
                userId = tokens.userId,
                accessToken = tokens.accessToken,
                refreshToken = tokens.refreshToken,
            )
            true
        }.getOrElse {
            backendSession.clearTokens()
            false
        }
    }
}
