package com.example.kursovikkmp.backend

import java.math.BigDecimal

internal interface PaymentGatewayClient {
    suspend fun confirm(paymentId: String, amount: BigDecimal): Boolean
    suspend fun void(paymentId: String): Boolean
    suspend fun refund(paymentId: String, amount: BigDecimal): Boolean
}

internal class MockPaymentGatewayClient : PaymentGatewayClient {
    override suspend fun confirm(paymentId: String, amount: BigDecimal): Boolean {
        System.err.println("INFO: MockPaymentGatewayClient.confirm(paymentId=$paymentId, amount=$amount)")
        return true
    }
    override suspend fun void(paymentId: String): Boolean {
        System.err.println("INFO: MockPaymentGatewayClient.void(paymentId=$paymentId)")
        return true
    }
    override suspend fun refund(paymentId: String, amount: BigDecimal): Boolean {
        System.err.println("INFO: MockPaymentGatewayClient.refund(paymentId=$paymentId, amount=$amount)")
        return true
    }
}

internal class NoopPaymentGatewayClient : PaymentGatewayClient {
    override suspend fun confirm(paymentId: String, amount: BigDecimal): Boolean = false
    override suspend fun void(paymentId: String): Boolean = false
    override suspend fun refund(paymentId: String, amount: BigDecimal): Boolean = false
}
