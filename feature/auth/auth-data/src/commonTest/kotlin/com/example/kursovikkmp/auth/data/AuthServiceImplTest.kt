package com.example.kursovikkmp.auth.data

import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.auth.AuthApi
import com.example.kursovikkmp.network.auth.DevicePinResponse
import com.example.kursovikkmp.network.auth.DeviceSessionDto
import com.example.kursovikkmp.network.auth.LoginRequest
import com.example.kursovikkmp.network.auth.LogoutRequest
import com.example.kursovikkmp.network.auth.PinChangeRequest
import com.example.kursovikkmp.network.auth.PinLoginRequest
import com.example.kursovikkmp.network.auth.PinSetRequest
import com.example.kursovikkmp.network.auth.RefreshRequest
import com.example.kursovikkmp.network.auth.RegisterRequest
import com.example.kursovikkmp.network.auth.SessionResponse
import com.example.kursovikkmp.network.auth.TokenResponse
import com.example.kursovikkmp.network.profile.UserDto
import com.example.kursovikkmp.remoteresult.RemoteResult
import com.example.kursovikkmp.settings.AppSettings
import com.russhwolf.settings.Settings
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthServiceImplTest {

    private fun createBackendSession(
        accessToken: String = "",
        refreshToken: String = "",
        pinConfigured: Boolean = false,
    ): BackendSession {
        val store = mutableMapOf<String, String>()
        if (accessToken.isNotBlank()) store["backend_access_token"] = accessToken
        if (refreshToken.isNotBlank()) store["backend_refresh_token"] = refreshToken
        if (pinConfigured) store["backend_pin_configured"] = "true"
        store["backend_device_id"] = "11111111-1111-1111-1111-111111111111"
        return BackendSession(AppSettings(object : Settings {
            override fun getString(key: String, defaultValue: String): String = store[key] ?: defaultValue
            override fun putString(key: String, value: String) { store[key] = value }
            override fun remove(key: String) {
                @Suppress("DEPRECATION")
                store.remove(key)
            }
            override fun getInt(key: String, defaultValue: Int): Int = store[key]?.toIntOrNull() ?: defaultValue
            override fun putInt(key: String, value: Int) { store[key] = value.toString() }
            override fun getLong(key: String, defaultValue: Long): Long = store[key]?.toLongOrNull() ?: defaultValue
            override fun putLong(key: String, value: Long) { store[key] = value.toString() }
            override fun getFloat(key: String, defaultValue: Float): Float = store[key]?.toFloatOrNull() ?: defaultValue
            override fun putFloat(key: String, value: Float) { store[key] = value.toString() }
            override fun getDouble(key: String, defaultValue: Double): Double = store[key]?.toDoubleOrNull() ?: defaultValue
            override fun putDouble(key: String, value: Double) { store[key] = value.toString() }
            override fun getBoolean(key: String, defaultValue: Boolean): Boolean = store[key]?.toBoolean() ?: defaultValue
            override fun putBoolean(key: String, value: Boolean) { store[key] = value.toString() }
            override fun hasKey(key: String): Boolean = key in store
            override fun clear() { store.clear() }
            override fun getIntOrNull(key: String): Int? = store[key]?.toIntOrNull()
            override fun getLongOrNull(key: String): Long? = store[key]?.toLongOrNull()
            override fun getStringOrNull(key: String): String? = store[key]
            override fun getFloatOrNull(key: String): Float? = store[key]?.toFloatOrNull()
            override fun getDoubleOrNull(key: String): Double? = store[key]?.toDoubleOrNull()
            override fun getBooleanOrNull(key: String): Boolean? = store[key]?.toBoolean()
            override val keys: Set<String> get() = store.keys
            override val size: Int get() = store.size
        }))
    }

    private fun fakeAuthApi(getSessionResult: RemoteResult<SessionResponse>): AuthApi =
        object : AuthApi {
            override suspend fun getSession(deviceId: String): RemoteResult<SessionResponse> = getSessionResult
            override suspend fun login(request: LoginRequest): RemoteResult<TokenResponse> =
                error("not used in tests")
            override suspend fun register(request: RegisterRequest): RemoteResult<TokenResponse> =
                error("not used in tests")
            override suspend fun refresh(request: RefreshRequest): RemoteResult<TokenResponse> =
                error("not used in tests")
            override suspend fun createPin(request: PinSetRequest): RemoteResult<Unit> =
                error("not used in tests")
            override suspend fun changePin(request: PinChangeRequest): RemoteResult<Unit> =
                error("not used in tests")
            override suspend fun loginByPin(request: PinLoginRequest): RemoteResult<TokenResponse> =
                error("not used in tests")
            override suspend fun getPinDevices(): RemoteResult<List<DevicePinResponse>> =
                error("not used in tests")
            override suspend fun revokePinDevice(deviceId: String): RemoteResult<Unit> =
                error("not used in tests")
            override suspend fun logout(request: LogoutRequest): RemoteResult<Unit> =
                error("not used in tests")
        }

    private val sessionResponse = SessionResponse(
        user = UserDto(
            id = "u1",
            email = "test@example.com",
            fullName = "Test User",
            phone = "+79130000000",
            avatarUrl = null,
            defaultAddressId = null,
            createdAt = "2026-01-01T00:00:00",
        ),
        device = DeviceSessionDto(pinEnabled = false),
        cartItemsCount = 0,
    )

    @Test
    fun restoreSessionWithoutTokensReturnsFalse() = runTest {
        val session = createBackendSession()
        val service = AuthServiceImpl(fakeAuthApi(RemoteResult.Success(sessionResponse)), session)
        assertFalse(service.restoreSession())
    }

    @Test
    fun restoreSessionSuccessReturnsTrue() = runTest {
        val session = createBackendSession(accessToken = "at", refreshToken = "rt")
        val service = AuthServiceImpl(fakeAuthApi(RemoteResult.Success(sessionResponse)), session)
        assertTrue(service.restoreSession())
    }

    @Test
    fun restoreSessionNetworkErrorKeepsSession() = runTest {
        val session = createBackendSession(accessToken = "at", refreshToken = "rt")
        val service = AuthServiceImpl(fakeAuthApi(RemoteResult.Error.NetworkError), session)
        assertTrue(service.restoreSession(), "NetworkError should keep session (return true)")
        assertTrue(session.accessToken.isNotBlank(), "Tokens should not be cleared on NetworkError")
    }

    @Test
    fun restoreSessionTimeoutErrorKeepsSession() = runTest {
        val session = createBackendSession(accessToken = "at", refreshToken = "rt")
        val service = AuthServiceImpl(fakeAuthApi(RemoteResult.Error.TimeoutError), session)
        assertTrue(service.restoreSession(), "TimeoutError should keep session (return true)")
    }

    @Test
    fun restoreSessionSerializationErrorKeepsSession() = runTest {
        val session = createBackendSession(accessToken = "at", refreshToken = "rt")
        val service = AuthServiceImpl(fakeAuthApi(RemoteResult.Error.SerializationError), session)
        assertTrue(service.restoreSession(), "SerializationError should keep session (return true)")
    }

    @Test
    fun restoreSessionServerSignErrorReturnsFalse() = runTest {
        val session = createBackendSession(accessToken = "at", refreshToken = "rt")
        val service = AuthServiceImpl(fakeAuthApi(RemoteResult.Error.ServerSignError), session)
        assertFalse(service.restoreSession(), "ServerSignError should force re-login (return false)")
    }

    @Test
    fun restoreSessionServerErrorReturnsFalse() = runTest {
        val session = createBackendSession(accessToken = "at", refreshToken = "rt")
        val service = AuthServiceImpl(
            fakeAuthApi(RemoteResult.Error.ServerError(code = 401, message = "Unauthorized")),
            session,
        )
        assertFalse(service.restoreSession(), "ServerError 401 should force re-login (return false)")
    }

    @Test
    fun hasSavedSessionWithTokens() {
        val session = createBackendSession(accessToken = "at", refreshToken = "rt")
        val service = AuthServiceImpl(fakeAuthApi(RemoteResult.Success(sessionResponse)), session)
        assertTrue(service.hasSavedSession())
    }

    @Test
    fun hasNoSavedSessionWithoutTokens() {
        val session = createBackendSession()
        val service = AuthServiceImpl(fakeAuthApi(RemoteResult.Success(sessionResponse)), session)
        assertFalse(service.hasSavedSession())
    }

    @Test
    fun clearTokensRemovesAllTokenData() {
        val session = createBackendSession(accessToken = "at", refreshToken = "rt", pinConfigured = true)
        session.clearTokens()
        assertTrue(session.accessToken.isBlank())
        assertTrue(session.refreshToken.isBlank())
    }
}
