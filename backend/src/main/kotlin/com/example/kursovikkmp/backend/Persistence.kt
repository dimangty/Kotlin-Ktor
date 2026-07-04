package com.example.kursovikkmp.backend

import java.sql.DriverManager
import java.util.Properties
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

internal interface BackendStateStore {
    fun load(): ShopStoreSnapshot?
    fun save(snapshot: ShopStoreSnapshot)

    companion object {
        fun fromEnvironment(json: Json): BackendStateStore {
            val jdbcUrl = System.getenv("DATABASE_URL")
                ?: System.getenv("JDBC_DATABASE_URL")
                ?: System.getenv("POSTGRES_HOST")?.let { host ->
                    val port = System.getenv("POSTGRES_PORT") ?: "5432"
                    val db = System.getenv("POSTGRES_DB") ?: "shopkmp"
                    "jdbc:postgresql://$host:$port/$db"
                }
            return if (jdbcUrl.isNullOrBlank()) {
                NoOpBackendStateStore
            } else {
                JdbcBackendStateStore(
                    jdbcUrl = jdbcUrl,
                    user = System.getenv("POSTGRES_USER") ?: "shopkmp",
                    password = System.getenv("POSTGRES_PASSWORD") ?: "shopkmp_secret",
                    json = json,
                )
            }
        }
    }
}

private object NoOpBackendStateStore : BackendStateStore {
    override fun load(): ShopStoreSnapshot? = null
    override fun save(snapshot: ShopStoreSnapshot) = Unit
}

private class JdbcBackendStateStore(
    private val jdbcUrl: String,
    private val user: String,
    private val password: String,
    private val json: Json,
) : BackendStateStore {
    init {
        runCatching {
            connection().use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate(
                        """
                        create table if not exists shop_state (
                            id varchar(64) primary key,
                            payload text not null,
                            updated_at timestamp not null default current_timestamp
                        )
                        """.trimIndent(),
                    )
                }
            }
        }.onFailure { error ->
            System.err.println("PostgreSQL state store is disabled: ${error.message}")
        }
    }

    override fun load(): ShopStoreSnapshot? = runCatching {
        connection().use { connection ->
            connection.prepareStatement("select payload from shop_state where id = ?").use { statement ->
                statement.setString(1, STATE_ID)
                statement.executeQuery().use { result ->
                    if (result.next()) {
                        json.decodeFromString<ShopStoreSnapshot>(result.getString("payload"))
                    } else {
                        null
                    }
                }
            }
        }
    }.onFailure { error ->
        System.err.println("Failed to load PostgreSQL state: ${error.message}")
    }.getOrNull()

    override fun save(snapshot: ShopStoreSnapshot) {
        runCatching {
            val payload = json.encodeToString(ShopStoreSnapshot.serializer(), snapshot)
            connection().use { connection ->
                connection.prepareStatement(
                    """
                    insert into shop_state(id, payload, updated_at)
                    values (?, ?, current_timestamp)
                    on conflict (id) do update set
                        payload = excluded.payload,
                        updated_at = current_timestamp
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, STATE_ID)
                    statement.setString(2, payload)
                    statement.executeUpdate()
                }
            }
        }.onFailure { error ->
            System.err.println("Failed to save PostgreSQL state: ${error.message}")
        }
    }

    private fun connection() =
        DriverManager.getConnection(
            jdbcUrl,
            Properties().apply {
                put("user", user)
                put("password", password)
            },
        )

    private companion object {
        const val STATE_ID = "default"
    }
}

@Serializable
internal data class ShopStoreSnapshot(
    val users: Map<String, UserRecord> = emptyMap(),
    val usersByEmail: Map<String, String> = emptyMap(),
    val pins: Map<String, DevicePinRecord> = emptyMap(),
    val carts: Map<String, Map<String, Int>> = emptyMap(),
    val addresses: Map<String, AddressRecord> = emptyMap(),
    val orders: Map<String, OrderRecord> = emptyMap(),
    val payments: Map<String, PaymentRecord> = emptyMap(),
    val reviews: Map<String, ReviewRecord> = emptyMap(),
    val products: Map<String, ProductRecord> = emptyMap(),
    val nextOrderNumber: Int = 1042,
)
