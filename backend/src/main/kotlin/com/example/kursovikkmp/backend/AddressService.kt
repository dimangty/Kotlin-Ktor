package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/** Сервис адресов доставки пользователя (CRUD). */
internal class AddressService {
    /** Все адреса пользователя. */
    suspend fun getAddresses(userId: String): List<AddressDto> = withContext(Dispatchers.IO) {
        transaction {
            AddressesTable.selectAll().where { AddressesTable.userId eq uuidFrom(userId) }
                .map { it.toAddressDto() }
        }
    }

    /** Создаёт адрес; первый адрес пользователя автоматически становится адресом по умолчанию. */
    suspend fun createAddress(userId: String, request: UpsertAddressRequest): AddressDto = withContext(Dispatchers.IO) {
        validateAddress(request)
        transaction {
            val addressId = uuid()
            AddressesTable.insert {
                it[AddressesTable.id] = uuidFrom(addressId)
                it[AddressesTable.userId] = uuidFrom(userId)
                it[AddressesTable.city] = request.city.trim()
                it[AddressesTable.street] = request.street.trim()
                it[AddressesTable.house] = request.house.trim()
                it[AddressesTable.apartment] = request.apartment.trim()
                it[AddressesTable.comment] = request.comment?.trim()
            }
            val user = requireUserById(userId)
            if (user.defaultAddressId == null) {
                UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                    it[UsersTable.defaultAddressId] = uuidFrom(addressId)
                }
            }
            AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.single().toAddressDto()
        }
    }

    /** Обновляет адрес; чужой адрес не раскрывается (тот же 404, что и несуществующий). */
    suspend fun updateAddress(userId: String, addressId: String, request: UpsertAddressRequest): AddressDto = withContext(Dispatchers.IO) {
        validateAddress(request)
        transaction {
            val row = AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
            if (row[AddressesTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
            }
            AddressesTable.update({ AddressesTable.id eq uuidFrom(addressId) }) {
                it[AddressesTable.city] = request.city.trim()
                it[AddressesTable.street] = request.street.trim()
                it[AddressesTable.house] = request.house.trim()
                it[AddressesTable.apartment] = request.apartment.trim()
                it[AddressesTable.comment] = request.comment?.trim()
            }
            AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.single().toAddressDto()
        }
    }

    /**
     * Удаляет адрес. Запрещено, если адрес используется активным заказом;
     * если адрес был адресом по умолчанию — ссылка в профиле сбрасывается.
     */
    suspend fun deleteAddress(userId: String, addressId: String) = withContext(Dispatchers.IO) {
        transaction {
            val row = AddressesTable.selectAll().where { AddressesTable.id eq uuidFrom(addressId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
            if (row[AddressesTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.NotFound, "ADDRESS_NOT_FOUND", "Address not found")
            }
            val isInActiveOrder = OrdersTable.selectAll().where {
                (OrdersTable.deliveryAddressId eq uuidFrom(addressId)) and
                    (OrdersTable.status neq OrderStatus.CANCELLED.name) and
                    (OrdersTable.status neq OrderStatus.COMPLETED.name)
            }.any()
            if (isInActiveOrder) {
                throw ApiException(HttpStatusCode.Conflict, "ADDRESS_IN_USE", "Address is used by active order")
            }
            AddressesTable.deleteWhere { AddressesTable.id eq uuidFrom(addressId) }
            val user = requireUserById(userId)
            if (user.defaultAddressId == addressId) {
                UsersTable.update({ UsersTable.id eq uuidFrom(userId) }) {
                    it[UsersTable.defaultAddressId] = null
                }
            }
        }
    }

    private fun requireUserById(userId: String): UserRecord =
        UsersTable.selectAll().where { UsersTable.id eq uuidFrom(userId) }.singleOrNull()?.toUserRecord()
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "User not found")
}
