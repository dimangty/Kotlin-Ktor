package com.example.kursovikkmp.network

class NetworkSettings {
    val serverUrl = "https://shopkmp.example.com"
    val apiV1Url = "$serverUrl/api/v1"
    val authUrl = "$apiV1Url/auth"
    val catalogUrl = "$apiV1Url/catalog"
    val productsUrl = "$apiV1Url/products"
    val cartUrl = "$apiV1Url/cart"
    val ordersUrl = "$apiV1Url/orders"
    val profileUrl = "$apiV1Url/profile"
}
