package com.example.core.validation

/**
 * Pure Kotlin validation helpers for Iranian patient records (offline, zero external dependencies).
 */
object PatientValidators {

    fun normalizeDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '۰'..'۹' -> sb.append('0' + (ch - '۰'))
                in '٠'..'٩' -> sb.append('0' + (ch - '٠'))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun normalizePersianText(input: String): String =
        input
            .replace('ي', 'ی')
            .replace('ك', 'ک')
            .replace('\u200C', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * Validates an optional Iranian 10-digit national ID (کد ملی) using the official mod-11 checksum.
     */
    fun isValidIranianNationalId(raw: String): Boolean {
        val digits = normalizeDigits(raw).trim()
        if (digits.isEmpty()) return true // optional field
        if (!digits.matches(Regex("^\\d{10}$"))) return false
        if (digits.toSet().size == 1) return false // reject 0000000000, 1111111111, etc.

        var sum = 0
        for (i in 0 until 9) {
            sum += (digits[i] - '0') * (10 - i)
        }
        val remainder = sum % 11
        val checkDigit = digits[9] - '0'
        return if (remainder < 2) {
            checkDigit == remainder
        } else {
            checkDigit == 11 - remainder
        }
    }

    /**
     * Validates Iranian phone number (mobile 09xxxxxxxxx or landline starting with 0, 8-11 digits).
     */
    fun isValidPhoneNumber(raw: String): Boolean {
        val digits = normalizeDigits(raw).filter { it.isDigit() }
        if (digits.isEmpty()) return false
        return digits.matches(Regex("^0\\d{7,10}$")) || digits.matches(Regex("^9\\d{9}$"))
    }

    fun normalizePhoneNumber(raw: String): String {
        val digits = normalizeDigits(raw).filter { it.isDigit() }
        return if (digits.length == 10 && digits.startsWith("9")) "0$digits" else digits
    }

    /**
     * Validates Jalali birth date string in YYYY/MM/DD or YYYY-MM-DD format.
     */
    fun isValidJalaliBirthDate(raw: String): Boolean {
        val trimmed = normalizeDigits(raw).trim()
        if (trimmed.isEmpty()) return true // optional
        val normalized = trimmed.replace('/', '-')
        val match = Regex("^(\\d{4})-(\\d{1,2})-(\\d{1,2})$").matchEntire(normalized) ?: return false
        val year = match.groupValues[1].toIntOrNull() ?: return false
        val month = match.groupValues[2].toIntOrNull() ?: return false
        val day = match.groupValues[3].toIntOrNull() ?: return false
        if (year !in 1280..1450) return false
        if (month !in 1..12) return false
        val maxDay = when (month) {
            in 1..6 -> 31
            in 7..11 -> 30
            else -> if (com.example.core.calendar.JalaliDate.isLeapYear(year)) 30 else 29
        }
        return day in 1..maxDay
    }

    fun normalizeJalaliDate(raw: String): String {
        val trimmed = normalizeDigits(raw).trim()
        if (trimmed.isEmpty()) return ""
        val match = Regex("^(\\d{4})[/-](\\d{1,2})[/-](\\d{1,2})$").matchEntire(trimmed)
            ?: return trimmed
        val y = match.groupValues[1].toInt()
        val m = match.groupValues[2].toInt()
        val d = match.groupValues[3].toInt()
        return "%04d-%02d-%02d".format(java.util.Locale.US, y, m, d)
    }

    fun formatJalaliDisplay(compactOrSlash: String): String {
        val normalized = normalizeJalaliDate(compactOrSlash)
        if (normalized.isEmpty()) return "—"
        return com.example.core.calendar.JalaliDate.toPersianDigits(normalized.replace('-', '/'))
    }
}
