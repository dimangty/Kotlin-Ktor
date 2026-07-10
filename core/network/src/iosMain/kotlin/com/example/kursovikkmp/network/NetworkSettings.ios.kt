package com.example.kursovikkmp.network

import platform.Foundation.NSBundle

internal actual fun defaultServerUrl(): String {
    val fromInfoPlist = (NSBundle.mainBundle.objectForInfoDictionaryKey("BackendServerURL") as? String)
        ?.takeIf { it.isNotBlank() }
    return fromInfoPlist ?: "http://127.0.0.1:8080"
}
