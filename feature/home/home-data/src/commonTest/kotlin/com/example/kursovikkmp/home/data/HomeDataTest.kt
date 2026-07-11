package com.example.kursovikkmp.home.data

import kotlin.test.Test
import kotlin.test.assertEquals

class HomeDataTest {

    @Test
    fun rubStringParsingHandlesDecimal() {
        val result = "1234.56".toRubString()
        assertEquals("1234.56", result)
    }

    @Test
    fun rubStringParsingHandlesInteger() {
        val result = "100".toRubString()
        assertEquals("100.00", result)
    }

    @Test
    fun rubStringParsingHandlesEmpty() {
        val result = "".toRubString()
        assertEquals("0.00", result)
    }

    @Test
    fun rubStringParsingNormalizesInteger() {
        val result = "42".toRubString()
        assertEquals("42.00", result)
    }
}
