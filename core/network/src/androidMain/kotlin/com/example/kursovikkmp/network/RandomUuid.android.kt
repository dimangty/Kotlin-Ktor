package com.example.kursovikkmp.network

import java.util.UUID

internal actual fun randomUuid(): String = UUID.randomUUID().toString()
