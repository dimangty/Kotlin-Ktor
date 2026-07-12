package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.sql.SQLException
import java.time.Instant

/**
 * Сервис платежей: просмотр, подтверждение, обработка вебхуков шлюза и возвраты.
 */
internal class PaymentService(private val orderService: OrderService, private val paymentGateway: PaymentGatewayClient) {
    /** Платёж пользователя; чужой платёж не раскрывается (тот же 404, что и несуществующий). */
    suspend fun getPayment(userId: String, paymentId: String): PaymentDto = withContext(Dispatchers.IO) {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            if (row[PaymentsTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            }
            row.toPaymentDto()
        }
    }

    /**
     * Подтверждение платежа в статусе PENDING.
     * Оплата при получении сразу переводится в CAPTURED, а заказ — в PAID;
     * карта/СБП переводятся в AUTHORIZED, клиенту возвращается URL страницы оплаты,
     * итоговый статус придёт вебхуком от шлюза.
     */
    suspend fun confirmPayment(userId: String, paymentId: String): PaymentConfirmResponse = withContext(Dispatchers.IO) {
        transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            if (row[PaymentsTable.userId].toString() != userId) {
                throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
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

    /**
     * Атомарная обработка вебхука платёжного шлюза. Возвращает false,
     * если вебхук с таким id уже обработан (идемпотентность обеспечивается
     * уникальным индексом: вставка webhookId и смена статуса в одной транзакции).
     * CAPTURED переводит заказ в PAID; FAILED помечает платёж неуспешным.
     */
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

    /**
     * Возврат платежа (admin) в статусе CAPTURED или AUTHORIZED.
     * Связанный незавершённый заказ отменяется с возвратом остатков на склад.
     * Вызов шлюза выполняется между транзакциями; при неудаче платёж
     * помечается REFUND_PENDING для повторной обработки.
     */
    suspend fun refundPayment(paymentId: String): PaymentDto = withContext(Dispatchers.IO) {
        val paymentInfo = transaction {
            val row = PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PAYMENT_NOT_FOUND", "Payment not found")
            val currentStatus = PaymentStatus.valueOf(row[PaymentsTable.status])
            if (currentStatus != PaymentStatus.CAPTURED && currentStatus != PaymentStatus.AUTHORIZED) {
                throw ApiException(HttpStatusCode.Conflict, "INVALID_PAYMENT_STATUS", "Payment cannot be refunded in current status")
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
            Pair(row[PaymentsTable.id], row[PaymentsTable.amount])
        }
        val (pid, amount) = paymentInfo
        val success = paymentGateway.refund(pid.toString(), amount)
        transaction {
            val nextStatus = if (success) PaymentStatus.REFUNDED else PaymentStatus.REFUND_PENDING
            PaymentsTable.update({ PaymentsTable.id eq pid }) {
                it[PaymentsTable.status] = nextStatus.name
            }
        }
        transaction {
            PaymentsTable.selectAll().where { PaymentsTable.id eq uuidFrom(paymentId) }.single().toPaymentDto()
        }
    }

    /** Удаляет записи об обработанных вебхуках старше заданного возраста. */
    suspend fun cleanupExpiredWebhooks(olderThanSeconds: Long): Int = withContext(Dispatchers.IO) {
        transaction {
            val cutoff = Instant.now().minusSeconds(olderThanSeconds)
            ProcessedWebhooksTable.deleteWhere { ProcessedWebhooksTable.processedAt less cutoff }
        }
    }
}
