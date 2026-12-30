package com.example

import com.example.core.validation.PatientValidators
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PatientValidatorsTest {

    @Test
    fun nationalId_validatesMod11Checksum() {
        assertTrue(PatientValidators.isValidIranianNationalId("")) // optional
        assertTrue(PatientValidators.isValidIranianNationalId("0012345679")) // valid checksum
        assertTrue(PatientValidators.isValidIranianNationalId("۰۰۱۲۳۴۵۶۷۹")) // Persian digits
        assertFalse(PatientValidators.isValidIranianNationalId("0012345670")) // bad checksum
        assertFalse(PatientValidators.isValidIranianNationalId("1111111111")) // all same
        assertFalse(PatientValidators.isValidIranianNationalId("12345")) // too short
    }

    @Test
    fun phoneNumber_normalizesAndValidates() {
        assertTrue(PatientValidators.isValidPhoneNumber("09123456789"))
        assertTrue(PatientValidators.isValidPhoneNumber("۰۹۱۲۳۴۵۶۷۸۹"))
        assertEquals("09123456789", PatientValidators.normalizePhoneNumber("۰۹۱۲-۳۴۵-۶۷۸۹"))
        assertEquals("09123456789", PatientValidators.normalizePhoneNumber("9123456789"))
        assertFalse(PatientValidators.isValidPhoneNumber("1234"))
        assertFalse(PatientValidators.isValidPhoneNumber(""))
    }

    @Test
    fun jalaliBirthDate_handlesLeapYears() {
        assertTrue(PatientValidators.isValidJalaliBirthDate("")) // optional
        assertTrue(PatientValidators.isValidJalaliBirthDate("1368/05/12"))
        assertTrue(PatientValidators.isValidJalaliBirthDate("1403/12/30")) // leap year
        assertFalse(PatientValidators.isValidJalaliBirthDate("1404/12/30")) // non-leap year
        assertFalse(PatientValidators.isValidJalaliBirthDate("1370/13/01")) // bad month
        assertEquals("1368-05-03", PatientValidators.normalizeJalaliDate("۱۳۶۸/۵/۳"))
    }
}
