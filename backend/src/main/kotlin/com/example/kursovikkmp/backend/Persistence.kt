package com.example.kursovikkmp.backend

// NoOpBackendStateStore — заглушка для совместимости с конструктором ShopStore.
// Хранение данных теперь реализовано через Exposed + PostgreSQL (DatabaseFactory).
internal object NoOpBackendStateStore : BackendStateStore {
    override fun load(): ShopStoreSnapshot? = null
    override fun save(snapshot: ShopStoreSnapshot) = Unit
}

internal interface BackendStateStore {
    fun load(): ShopStoreSnapshot?
    fun save(snapshot: ShopStoreSnapshot)
}

@kotlinx.serialization.Serializable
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
