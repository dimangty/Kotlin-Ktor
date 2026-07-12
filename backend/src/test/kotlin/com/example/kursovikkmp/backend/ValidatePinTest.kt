package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Тесты валидации PIN-кода.
 * Проверяют энтропию, повторяющиеся паттерны, чёрный список,
 * ограничения длины и допустимые символы.
 */
class ValidatePinTest {

    /** Проверяет, что корректные случайные PIN-коды принимаются (4 и 6 цифр). */
    @Test
    fun acceptsValidRandomPin() {
        validatePin("4821")
        validatePin("5139")
        validatePin("9264")
        validatePin("739104")
    }

    /** Проверяет, что PIN-коды из одинаковых цифр (1111, 0000) отклоняются. */
    @Test
    fun rejectsAllSameDigit() {
        assertRejects("1111")
        assertRejects("222222")
        assertRejects("0000")
    }

    /** Проверяет отклонение повторяющихся двухцифровых паттернов (1212, 1010). */
    @Test
    fun rejectsRepeatingTwoDigitPattern() {
        assertRejects("1212")
        assertRejects("1010")
        assertRejects("252525")
        assertRejects("1313")
    }

    /** Проверяет отклонение парных цифровых паттернов (1122, 0011, 9988). */
    @Test
    fun rejectsPairedDigitPattern() {
        assertRejects("1122")
        assertRejects("0011")
        assertRejects("2233")
        assertRejects("9988")
        assertRejects("112233")
    }

    /** Проверяет отклонение повторяющихся блоков цифр (123123, 456456). */
    @Test
    fun rejectsRepeatingBlockPattern() {
        assertRejects("123123")
        assertRejects("456456")
    }

    /** Проверяет отклонение последовательностей с низкой энтропией (1234, 9876). */
    @Test
    fun rejectsLowEntropySequences() {
        assertRejects("1234")
        assertRejects("2345")
        assertRejects("9876")
        assertRejects("12345")
        assertRejects("123456")
    }

    /** Проверяет чёрный список тривиальных PIN-кодов (1234, 4321, 0123). */
    @Test
    fun rejectsTrivialPinsBlacklist() {
        assertRejects("1234")
        assertRejects("4321")
        assertRejects("0123")
    }

    /** Проверяет, что PIN-коды короче 4 цифр отклоняются. */
    @Test
    fun rejectsTooShort() {
        assertRejects("12")
        assertRejects("1")
    }

    /** Проверяет, что PIN-коды длиннее 6 цифр отклоняются. */
    @Test
    fun rejectsTooLong() {
        assertRejects("12345678")
        assertRejects("1234567")
    }

    /** Проверяет, что PIN-коды с нецифровыми символами (буквы) отклоняются. */
    @Test
    fun rejectsNonDigits() {
        assertRejects("12ab")
        assertRejects("abcd")
    }

    /** Вспомогательный метод: проверяет, что PIN отклонён с 400 и кодом VALIDATION_ERROR. */
    private fun assertRejects(pin: String) {
        val e = assertFailsWith<ApiException> { validatePin(pin) }
        assertTrue(e.status == HttpStatusCode.BadRequest, "Expected 400 for pin=$pin but got ${e.status}")
        assertTrue(e.code == "VALIDATION_ERROR", "Expected VALIDATION_ERROR for pin=$pin but got ${e.code}")
    }
}
