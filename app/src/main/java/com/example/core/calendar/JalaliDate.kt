package com.example.core.calendar

import java.util.Calendar

/**
 * Pure Kotlin Gregorian <-> Jalali (Solar Hijri / Shamsi) calendar utility.
 * Works fully offline on Android API 24+ (Android 7/8+) with zero external dependencies.
 * Based on the standard Kazimierz M. Borkowski / Iranian calendar astronomical cycle algorithm.
 */
data class JalaliDate(
    val year: Int,
    val month: Int,
    val day: Int
) : Comparable<JalaliDate> {

    init {
        require(month in 1..12) { "ماه شمسی باید بین ۱ تا ۱۲ باشد: $month" }
        require(day in 1..31) { "روز شمسی باید بین ۱ تا ۳۱ باشد: $day" }
    }

    override fun compareTo(other: JalaliDate): Int =
        compareValuesBy(this, other, JalaliDate::year, JalaliDate::month, JalaliDate::day)

    fun toCompactIso(): String =
        "%04d-%02d-%02d".format(java.util.Locale.US, year, month, day)

    fun toPersianNumeric(separator: String = "/"): String =
        toPersianDigits("%04d%s%02d%s%02d".format(java.util.Locale.US, year, separator, month, separator, day))

    fun toPersianLong(): String {
        val monthName = MONTH_NAMES[month - 1]
        return "${toPersianDigits(day.toString())} $monthName ${toPersianDigits(year.toString())}"
    }

    fun toPersianWithWeekday(dayOfWeekCalendar: Int): String {
        val weekday = weekdayNameFromCalendar(dayOfWeekCalendar)
        return "$weekday، ${toPersianLong()}"
    }

    companion object {
        val MONTH_NAMES = listOf(
            "فروردین", "اردیبهشت", "خرداد",
            "تیر", "مرداد", "شهریور",
            "مهر", "آبان", "آذر",
            "دی", "بهمن", "اسفند"
        )

        fun weekdayNameFromCalendar(calendarDayOfWeek: Int): String = when (calendarDayOfWeek) {
            Calendar.SATURDAY -> "شنبه"
            Calendar.SUNDAY -> "یکشنبه"
            Calendar.MONDAY -> "دوشنبه"
            Calendar.TUESDAY -> "سه‌شنبه"
            Calendar.WEDNESDAY -> "چهارشنبه"
            Calendar.THURSDAY -> "پنجشنبه"
            Calendar.FRIDAY -> "جمعه"
            else -> ""
        }

        fun today(): JalaliDate {
            val cal = Calendar.getInstance()
            return fromGregorian(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
        }

        fun todayFormattedWithWeekday(): String {
            val cal = Calendar.getInstance()
            val jalali = fromGregorian(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
            return jalali.toPersianWithWeekday(cal.get(Calendar.DAY_OF_WEEK))
        }

        fun fromTimestamp(epochMillis: Long): JalaliDate {
            val cal = Calendar.getInstance().apply { timeInMillis = epochMillis }
            return fromGregorian(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
        }

        fun fromGregorian(gy: Int, gm: Int, gd: Int): JalaliDate {
            val gdm = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)
            val gy2 = if (gm > 2) gy + 1 else gy
            var days = 355666 + (365 * gy) + ((gy2 + 3) / 4) - ((gy2 + 99) / 100) + ((gy2 + 399) / 400) + gd + gdm[gm - 1]
            var jy = -1595 + (33 * (days / 12053))
            days %= 12053
            jy += 4 * (days / 1461)
            days %= 1461
            if (days > 365) {
                jy += (days - 1) / 365
                days = (days - 1) % 365
            }
            val jm: Int
            val jd: Int
            if (days < 186) {
                jm = 1 + (days / 31)
                jd = 1 + (days % 31)
            } else {
                jm = 7 + ((days - 186) / 30)
                jd = 1 + ((days - 186) % 30)
            }
            return JalaliDate(jy, jm, jd)
        }

        fun isLeapYear(jy: Int): Boolean {
            val gy = jy + 621
            val mod = jy % 33
            return (mod == 1 || mod == 5 || mod == 9 || mod == 13 || mod == 17 || mod == 22 || mod == 26 || mod == 30)
                .takeIf { jy in 1244..1472 }
                ?: ((gy % 4 == 0 && gy % 100 != 0) || (gy % 400 == 0))
        }

        fun toPersianDigits(input: String): String {
            val persianDigits = charArrayOf('۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹')
            val sb = StringBuilder(input.length)
            for (ch in input) {
                if (ch in '0'..'9') {
                    sb.append(persianDigits[ch - '0'])
                } else {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }
    }
}
