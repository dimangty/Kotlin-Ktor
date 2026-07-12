package com.example.kursovikkmp.backend

import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Лёгкий HTTP-клиент OpenSearch для индекса "products".
 * Все методы «мягкие»: сетевые ошибки логируются и возвращают false/null,
 * не прерывая запрос — поиск переключится на PostgreSQL.
 */
internal class OpenSearchClient(
    private val baseUrl: String = System.getenv("OPENSEARCH_URL") ?: "http://localhost:9200",
) {
    private val logger = LoggerFactory.getLogger(OpenSearchClient::class.java)
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    /** Создаёт индекс products с маппингом полей (если ещё не создан). */
    suspend fun ensureIndex(): Boolean = withContext(Dispatchers.IO) {
        try {
            val response = httpClient.send(
                HttpRequest.newBuilder(URI.create("$baseUrl/products"))
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(PRODUCTS_INDEX_MAPPING))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            response.statusCode() in 200..201
        } catch (e: Exception) {
            logger.warn("OpenSearch ensureIndex failed: ${e.message}", e)
            false
        }
    }

    /** Индексирует (создаёт или заменяет) документ товара. */
    suspend fun indexDocument(productId: String, json: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val response = httpClient.send(
                HttpRequest.newBuilder(URI.create("$baseUrl/products/_doc/$productId"))
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(json))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            response.statusCode() in 200..201
        } catch (e: Exception) {
            logger.warn("OpenSearch indexDocument $productId failed: ${e.message}", e)
            false
        }
    }

    /** Удаляет документ товара из индекса (404 считается успехом — документа уже нет). */
    suspend fun deleteDocument(productId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val response = httpClient.send(
                HttpRequest.newBuilder(URI.create("$baseUrl/products/_doc/$productId"))
                    .DELETE()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            response.statusCode() in 200..404
        } catch (e: Exception) {
            logger.warn("OpenSearch deleteDocument $productId failed: ${e.message}", e)
            false
        }
    }

    /** Массовая индексация документов через Bulk API (формат NDJSON). */
    suspend fun bulkIndex(documents: List<Pair<String, String>>): Boolean = withContext(Dispatchers.IO) {
        if (documents.isEmpty()) return@withContext true
        try {
            val body = buildString {
                for ((id, json) in documents) {
                    appendLine("""{"index":{"_index":"products","_id":"$id"}}""")
                    appendLine(json)
                }
            }
            val response = httpClient.send(
                HttpRequest.newBuilder(URI.create("$baseUrl/_bulk"))
                    .header("Content-Type", "application/x-ndjson")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            response.statusCode() in 200..201
        } catch (e: Exception) {
            logger.warn("OpenSearch bulkIndex failed: ${e.message}", e)
            false
        }
    }

    /**
     * Полнотекстовый multi_match-поиск по имени (вес x3) и описанию.
     * Возвращает id товаров в порядке релевантности; null — при ошибке или пустом результате.
     */
    suspend fun search(query: String, from: Int, size: Int): List<String>? = withContext(Dispatchers.IO) {
        try {
            val request = SearchRequest(
                query = MultiMatchQuery(
                    multi_match = MultiMatchFields(
                        query = query,
                        fields = listOf("name^3", "description")
                    )
                ),
                from = from,
                size = size
            )
            val body = json.encodeToString(SearchRequest.serializer(), request)
            val response = httpClient.send(
                HttpRequest.newBuilder(URI.create("$baseUrl/products/_search"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            if (response.statusCode() == 200) {
                val searchResponse = json.decodeFromString(SearchResponse.serializer(), response.body())
                val hits = searchResponse.hits.hits.map { it._id }
                hits.ifEmpty { null }
            } else null
        } catch (e: Exception) {
            logger.warn("OpenSearch search failed: ${e.message}", e)
            null
        }
    }

    /** Проверяет, пуст ли индекс (для решения о первичной массовой индексации). */
    suspend fun isIndexEmpty(): Boolean? = withContext(Dispatchers.IO) {
        try {
            val response = httpClient.send(
                HttpRequest.newBuilder(URI.create("$baseUrl/products/_count"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"query":{"match_all":{}}}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            if (response.statusCode() == 200) {
                val body = response.body()
                runCatching {
                    val count = Regex(""""count":(\d+)""").find(body)?.groupValues?.get(1)?.toIntOrNull()
                    count != null && count == 0
                }.getOrDefault(false)
            } else null
        } catch (e: Exception) {
            logger.warn("OpenSearch isIndexEmpty failed: ${e.message}", e)
            null
        }
    }

    @Serializable
    internal data class SearchRequest(val query: MultiMatchQuery, val size: Int = 200, val from: Int = 0)

    @Serializable
    internal data class MultiMatchQuery(val multi_match: MultiMatchFields)

    @Serializable
    internal data class MultiMatchFields(val query: String, val fields: List<String>)

    @Serializable
    internal data class SearchResponse(val hits: Hits)

    @Serializable
    internal data class Hits(val hits: List<Hit>)

    @Serializable
    internal data class Hit(val _id: String)

    companion object {
        val instance: OpenSearchClient by lazy { OpenSearchClient() }

        private val PRODUCTS_INDEX_MAPPING = """
            {
              "settings": {
                "number_of_shards": 1,
                "number_of_replicas": 0
              },
              "mappings": {
                "properties": {
                  "name": { "type": "text" },
                  "description": { "type": "text" },
                  "category": { "type": "keyword" },
                  "price": { "type": "double" }
                }
              }
            }
        """.trimIndent()
    }
}
