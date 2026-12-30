package com.example

import com.example.core.calendar.JalaliDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JalaliDateTest {

    @Test
    fun nowruz_2025_convertsTo_1404_01_01() {
        val result = JalaliDate.fromGregorian(2025, 3, 21)
        assertEquals(JalaliDate(1404, 1, 1), result)
        assertEquals("1404-01-01", result.toCompactIso())
        assertEquals("۱ فروردین ۱۴۰۴", result.toPersianLong())
    }

    @Test
    fun nowruz_2024_leapYear_convertsTo_1403_01_01() {
        val result = JalaliDate.fromGregorian(2024, 3, 20)
        assertEquals(JalaliDate(1403, 1, 1), result)
        assertTrue(JalaliDate.isLeapYear(1403))
    }

    @Test
    fun lateDecember_2026_convertsCorrectly() {
        val result = JalaliDate.fromGregorian(2026, 12, 29)
        assertEquals(JalaliDate(1405, 10, 8), result)
    }

    @Test
    fun toPersianDigits_convertsAllAsciiDigits() {
        assertEquals("۱۴۰۵/۱۰/۰۸", JalaliDate.toPersianDigits("1405/10/08"))
    }
}
