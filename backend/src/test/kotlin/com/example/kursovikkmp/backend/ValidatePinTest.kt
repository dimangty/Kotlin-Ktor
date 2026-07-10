package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ValidatePinTest {

    @Test
    fun acceptsValidRandomPin() {
        validatePin("4821")
        validatePin("5139")
        validatePin("9264")
        validatePin("739104")
    }

    @Test
    fun rejectsAllSameDigit() {
        assertRejects("1111")
        assertRejects("222222")
        assertRejects("0000")
    }

    @Test
    fun rejectsRepeatingTwoDigitPattern() {
        assertRejects("1212")
        assertRejects("1010")
        assertRejects("252525")
        assertRejects("1313")
    }

    @Test
    fun rejectsPairedDigitPattern() {
        assertRejects("1122")
        assertRejects("0011")
        assertRejects("2233")
        assertRejects("9988")
        assertRejects("112233")
    }

    @Test
    fun rejectsRepeatingBlockPattern() {
        assertRejects("123123")
        assertRejects("456456")
    }

    @Test
    fun rejectsLowEntropySequences() {
        assertRejects("1234")
        assertRejects("2345")
        assertRejects("9876")
        assertRejects("12345")
        assertRejects("123456")
    }

    @Test
    fun rejectsTrivialPinsBlacklist() {
        assertRejects("1234")
        assertRejects("4321")
        assertRejects("0123")
    }

    @Test
    fun rejectsTooShort() {
        assertRejects("12")
        assertRejects("1")
    }

    @Test
    fun rejectsTooLong() {
        assertRejects("12345678")
        assertRejects("1234567")
    }

    @Test
    fun rejectsNonDigits() {
        assertRejects("12ab")
        assertRejects("abcd")
    }

    private fun assertRejects(pin: String) {
        val e = assertFailsWith<ApiException> { validatePin(pin) }
        assertTrue(e.status == HttpStatusCode.BadRequest, "Expected 400 for pin=$pin but got ${e.status}")
        assertTrue(e.code == "VALIDATION_ERROR", "Expected VALIDATION_ERROR for pin=$pin but got ${e.code}")
    }
}
