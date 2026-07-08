package com.example.kursovikkmp.network

import platform.Foundation.NSUUID

internal actual fun randomUuid(): String = NSUUID().UUIDString().lowercase()
