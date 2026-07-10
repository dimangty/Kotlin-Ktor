package com.example.kursovikkmp.network.api

import com.example.kursovikkmp.network.NetworkSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

internal actual class ApiHttpClient(
    json: Json,
    networkSettings: NetworkSettings,
) {
    actual val client = HttpClient(OkHttp) {
        expectSuccess = false
        install(ContentNegotiation) {
            json(json)
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 30_000
        }
        install(Logging) {
            logger = object : Logger {
                override fun log(message: String) {
                    android.util.Log.i("KtorClient", message)
                }
            }
            level = LogLevel.HEADERS
            sanitizeHeader { header ->
                header == io.ktor.http.HttpHeaders.Authorization
            }
        }
        defaultRequest {
            url(networkSettings.serverUrl)
            contentType(ContentType.Application.Json)
        }
    }
}
