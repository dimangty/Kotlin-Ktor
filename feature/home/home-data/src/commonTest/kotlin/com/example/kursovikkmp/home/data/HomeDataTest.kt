package com.example.kursovikkmp.home.data

import kotlin.test.Test
import kotlin.test.assertEquals

class HomeDataTest {

    @Test
    fun rubStringParsingHandlesDecimal() {
        val result = "1234.56".toRubDouble()
        assertEquals(1234.56, result)
    }

    @Test
    fun rubStringParsingHandlesInteger() {
        val result = "100".toRubDouble()
        assertEquals(100.0, result)
    }

    @Test
    fun rubStringParsingHandlesInvalid() {
        val result = "abc".toRubDouble()
        assertEquals(0.0, result)
    }

    @Test
    fun rubStringParsingHandlesSplitBeforeDot() {
        val result = "42".toRubDouble()
        assertEquals(42.0, result)
    }
}
