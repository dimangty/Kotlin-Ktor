package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction
import java.sql.SQLException
import java.time.Instant

internal class PaymentService(private val orderService: OrderService) {
    suspend fun getPayment(userId: String, paymentId: String): PaymentDto = withContext(Dispatchers.IO) {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            if (row[PaymentsTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "PAYMENT_FORBIDDEN", "Payment belongs to another user")
            }
            row.toPaymentDto()
        }
    }

    suspend fun confirmPayment(userId: String, paymentId: String): PaymentConfirmResponse = withContext(Dispatchers.IO) {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            if (row[PaymentsTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.Forbidden, "PAYMENT_FORBIDDEN", "Payment belongs to another user")
            }
            val currentStatus = PaymentStatus.valueOf(row[PaymentsTable.status])
            if (currentStatus != PaymentStatus.PENDING) {
                throw ApiException(HttpStatusCode.Conflict, "INVALID_PAYMENT_STATUS", "Payment must be in PENDING status")
            }
            val method = PaymentMethod.valueOf(row[PaymentsTable.method])
            when (method) {
                PaymentMethod.ON_DELIVERY -> {
                    val transactionId = "cash-${uuid()}"
                    PaymentsTable.update({ PaymentsTable.id eq uuidFrom(paymentId) }) {
                        it[PaymentsTable.status] = PaymentStatus.CAPTURED.name
                        it[PaymentsTable.transactionId] = transactionId
                    }
                    OrdersTable.update({ OrdersTable.id eq row[PaymentsTable.orderId] }) {
                        it[OrdersTable.status] = OrderStatus.PAID.name
                    }
                    PaymentConfirmResponse(
                        paymentId = paymentId,
                        status = PaymentStatus.CAPTURED,
                        paymentUrl = null,
                    )
                }
                else -> {
                    val transactionId = "pay-${uuid()}"
                    PaymentsTable.update({ PaymentsTable.id eq uuidFrom(paymentId) }) {
                        it[PaymentsTable.status] = PaymentStatus.AUTHORIZED.name
                        it[PaymentsTable.transactionId] = transactionId
                    }
                    PaymentConfirmResponse(
                        paymentId = paymentId,
                        status = PaymentStatus.AUTHORIZED,
                        paymentUrl = "https://payments.local/checkout/$paymentId",
                    )
                }
            }
        }
    }

    suspend fun paymentWebhookAtomic(request: PaymentWebhookRequest, webhookId: String): Boolean = withContext(Dispatchers.IO) {
        transaction {
            try {
                ProcessedWebhooksTable.insert {
                    it[ProcessedWebhooksTable.webhookId] = webhookId
                    it[ProcessedWebhooksTable.processedAt] = nowInstant()
                }
            } catch (e: org.jetbrains.exposed.exceptions.ExposedSQLException) {
                val sqlState = (e.cause as? SQLException)?.sqlState
                if (sqlState == "23505") {
                    return@transaction false
                }
                throw e
            }
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(request.paymentId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            val currentStatus = PaymentStatus.valueOf(row[PaymentsTable.status])
            if (currentStatus != PaymentStatus.AUTHORIZED) {
                throw ApiException(HttpStatusCode.Conflict, "INVALID_PAYMENT_STATUS", "Payment must be in AUTHORIZED status for webhook")
            }
            val nextStatus = when (request.status) {
                PaymentWebhookStatus.CAPTURED -> PaymentStatus.CAPTURED
                PaymentWebhookStatus.FAILED -> PaymentStatus.FAILED
            }
            PaymentsTable.update({ PaymentsTable.id eq uuidFrom(request.paymentId) }) {
                it[PaymentsTable.status] = nextStatus.name
                request.transactionId?.let { txId -> it[PaymentsTable.transactionId] = txId }
            }
            if (nextStatus == PaymentStatus.CAPTURED) {
                OrdersTable.update({ OrdersTable.id eq row[PaymentsTable.orderId] }) {
                    it[OrdersTable.status] = OrderStatus.PAID.name
                }
            }
            true
        }
    }

    suspend fun refundPayment(paymentId: String): PaymentDto = withContext(Dispatchers.IO) {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            val currentStatus = PaymentStatus.valueOf(row[PaymentsTable.status])
            if (currentStatus != PaymentStatus.CAPTURED && currentStatus != PaymentStatus.AUTHORIZED) {
                throw ApiException(HttpStatusCode.Conflict, "INVALID_PAYMENT_STATUS", "Payment cannot be refunded in current status")
            }
            PaymentsTable.update({ PaymentsTable.id eq uuidFrom(paymentId) }) {
                it[PaymentsTable.status] = PaymentStatus.REFUNDED.name
            }
            val orderId = row[PaymentsTable.orderId]
            val orderRow = OrdersTable.selectAll().where { OrdersTable.id eq orderId }.forUpdate().singleOrNull()
            if (orderRow != null) {
                val orderStatus = OrderStatus.valueOf(orderRow[OrdersTable.status])
                if (orderStatus != OrderStatus.CANCELLED && orderStatus != OrderStatus.COMPLETED) {
                    val updated = OrdersTable.update({
                        (OrdersTable.id eq orderId) and
                            (OrdersTable.status neq OrderStatus.CANCELLED.name) and
                            (OrdersTable.status neq OrderStatus.COMPLETED.name)
                    }) {
                        it[OrdersTable.status] = OrderStatus.CANCELLED.name
                    }
                    if (updated > 0) {
                        orderService.returnOrderStock(orderId.toString())
                    }
                }
            }
            PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.single().toPaymentDto()
        }
    }

    suspend fun cleanupExpiredWebhooks(olderThanSeconds: Long): Int = withContext(Dispatchers.IO) {
        transaction {
            val cutoff = Instant.now().minusSeconds(olderThanSeconds)
            val expired = ProcessedWebhooksTable.selectAll()
                .where { ProcessedWebhooksTable.processedAt less cutoff }
                .map { it[ProcessedWebhooksTable.webhookId] }
            expired.forEach { id ->
                ProcessedWebhooksTable.deleteWhere { ProcessedWebhooksTable.webhookId eq id }
            }
            expired.size
        }
    }
}
