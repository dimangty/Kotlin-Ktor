package com.example.kursovikkmp.backend

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.interfaces.RSAKeyProvider
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class KeycloakAuthBackendSignatureTest {

    private data class KeyPair(val public: RSAPublicKey, val private: RSAPrivateKey)

    private fun generateRsaKeyPair(keySize: Int = 2048): KeyPair {
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(keySize)
        val pair = gen.generateKeyPair()
        return KeyPair(pair.public as RSAPublicKey, pair.private as RSAPrivateKey)
    }

    private fun rsaKeyProvider(keyId: String, publicKey: RSAPublicKey): RSAKeyProvider =
        object : RSAKeyProvider {
            override fun getPublicKeyById(id: String): RSAPublicKey {
                return if (id == keyId) publicKey
                else throw IllegalArgumentException("Unknown key $id")
            }
            override fun getPrivateKey(): RSAPrivateKey? = null
            override fun getPrivateKeyId(): String? = null
        }

    private fun signJwt(
        privateKey: RSAPrivateKey,
        publicKey: RSAPublicKey,
        keyId: String,
        issuer: String,
        subject: String,
        email: String? = null,
        name: String? = null,
    ): String {
        val algorithm = Algorithm.RSA256(publicKey, privateKey)
        val builder = JWT.create()
            .withIssuer(issuer)
            .withSubject(subject)
            .withKeyId(keyId)
            .withExpiresAt(Date(System.currentTimeMillis() + 3600_000))
        if (email != null) builder.withClaim("email", email)
        if (name != null) builder.withClaim("name", name)
        return builder.sign(algorithm)
    }

    @Test
    fun forgedTokenWithWrongSignatureRejected() = runBlocking {
        val legitKeys = generateRsaKeyPair()
        val forgedKeys = generateRsaKeyPair()
        val issuer = "http://localhost:8080/realms/test"
        val keyId = "legit-key-id"

        val backend = KeycloakAuthBackend(
            baseUrl = "http://localhost:8080",
            realm = "test",
            clientId = "test-client",
            clientSecret = "secret",
            exchangeClientId = null,
            exchangeClientSecret = null,
            adminUser = null,
            adminPassword = null,
            rsaKeyProviderOverride = rsaKeyProvider(keyId, legitKeys.public),
        )

        val forgedToken = signJwt(
            forgedKeys.private, forgedKeys.public, keyId, issuer,
            "test-user", "test@example.com", "Test User",
        )

        val exception = assertFailsWith<ApiException> {
            backend.principal(forgedToken)
        }
        assertEquals(HttpStatusCode.Unauthorized, exception.status)
        assertEquals("INVALID_TOKEN", exception.code)
    }

    @Test
    fun legitimateTokenWithValidSignatureAccepted() = runBlocking {
        val keys = generateRsaKeyPair()
        val issuer = "http://localhost:8080/realms/test"
        val keyId = "legit-key-id"

        val backend = KeycloakAuthBackend(
            baseUrl = "http://localhost:8080",
            realm = "test",
            clientId = "test-client",
            clientSecret = "secret",
            exchangeClientId = null,
            exchangeClientSecret = null,
            adminUser = null,
            adminPassword = null,
            rsaKeyProviderOverride = rsaKeyProvider(keyId, keys.public),
        )

        val token = signJwt(
            keys.private, keys.public, keyId, issuer,
            "test-user-42", "test@example.com", "Test User",
        )

        val principal = backend.principal(token)

        assertNotNull(principal)
        assertEquals("test-user-42", principal.userId)
        assertEquals("test@example.com", principal.email)
        assertEquals("Test User", principal.fullName)
    }
}
