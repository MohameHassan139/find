package com.example.myapplication.chat.utils

import com.example.myapplication.utils.LocaleHelper
import java.text.SimpleDateFormat
import java.util.*

object DateUtils {

    const val ONLINE_WINDOW_MS = 45_000L
    private const val FUTURE_CLOCK_SKEW_TOLERANCE_MS = 60_000L

    private val ISO_FRACTION_REGEX = Regex("""\.(\d+)""")
    private val ISO_COLON_TZ_REGEX = Regex("""([+-]\d{2}):(\d{2})$""")
    private val HAS_TZ_REGEX = Regex("""([+-]\d{4})$""")

    /**
     * Parses backend ISO-8601 and UTC SQL timestamps accurately to milliseconds.
     * Supports microsecond timestamps (e.g. `2026-12-08T20:35:00.800000Z`), explicit offsets
     * (`+00:00`, `+03:00`), plain `Z`, and space-separated UTC (`yyyy-MM-dd HH:mm:ss`).
     */
    fun parseTimestamp(dateString: String?): Date? {
        val raw = dateString?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            var normalized = if (raw.length >= 19 && raw[10] == ' ') {
                raw.substring(0, 10) + "T" + raw.substring(11)
            } else {
                raw
            }

            normalized = when {
                normalized.endsWith("Z", ignoreCase = true) ->
                    normalized.dropLast(1) + "+0000"
                ISO_COLON_TZ_REGEX.containsMatchIn(normalized) ->
                    ISO_COLON_TZ_REGEX.replace(normalized, "$1$2")
                HAS_TZ_REGEX.containsMatchIn(normalized) ->
                    normalized
                else ->
                    normalized + "+0000"
            }

            val hasFraction = ISO_FRACTION_REGEX.containsMatchIn(normalized)
            if (hasFraction) {
                normalized = ISO_FRACTION_REGEX.replace(normalized) { m ->
                    val digits = m.groupValues[1]
                    "." + digits.padEnd(3, '0').substring(0, 3)
                }
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).parse(normalized)
            } else {
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).parse(normalized)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Compares two timestamps as instants (within 1 second) rather than raw strings, since
     * different endpoints may format the same instant with or without fractional microseconds.
     */
    fun isSameInstant(a: String?, b: String?): Boolean {
        if (a == b) return true
        val da = parseTimestamp(a) ?: return false
        val db = parseTimestamp(b) ?: return false
        return kotlin.math.abs(da.time - db.time) < 1_000L
    }

    /**
     * Online = `isOnline != false` AND `lastSeenAt` within 45 seconds.
     */
    fun isUserOnline(
        lastSeenAt: String?,
        isOnline: Boolean? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (isOnline == false) return false
        val date = parseTimestamp(lastSeenAt) ?: return false
        val diffMillis = nowMillis - date.time
        return diffMillis in -FUTURE_CLOCK_SKEW_TOLERANCE_MS..ONLINE_WINDOW_MS
    }

    fun formatMessageTime(dateString: String?): String {
        if (dateString.isNullOrEmpty()) return ""
        val date = parseTimestamp(dateString) ?: return LocaleHelper.toEnglishNumbers(dateString)
        return try {
            val outputFmt = SimpleDateFormat("h:mm a", Locale.US)
            LocaleHelper.toEnglishNumbers(outputFmt.format(date))
        } catch (_: Exception) {
            LocaleHelper.toEnglishNumbers(dateString)
        }
    }

    /** [yesterdayLabel] is caller-supplied (rather than hardcoded here) so this stays a
     * pure, locale-agnostic function callers can pass a localized string into — see
     * R.string.yesterday at each call site. */
    fun formatConversationTime(dateString: String?, yesterdayLabel: String): String {
        if (dateString.isNullOrEmpty()) return ""
        val date = parseTimestamp(dateString) ?: return LocaleHelper.toEnglishNumbers(dateString)
        return try {
            val calendar = Calendar.getInstance()
            val today = Calendar.getInstance()
            calendar.time = date
            val text = when {
                isSameDay(calendar, today) -> {
                    val fmt = SimpleDateFormat("h:mm a", Locale.US)
                    fmt.format(date)
                }
                isYesterday(calendar, today) -> yesterdayLabel
                else -> {
                    val fmt = SimpleDateFormat("dd/MM", Locale.US)
                    fmt.format(date)
                }
            }
            LocaleHelper.toEnglishNumbers(text)
        } catch (_: Exception) {
            LocaleHelper.toEnglishNumbers(dateString)
        }
    }

    private fun isSameDay(c1: Calendar, c2: Calendar) =
        c1.get(Calendar.YEAR) == c2.get(Calendar.YEAR) &&
                c1.get(Calendar.DAY_OF_YEAR) == c2.get(Calendar.DAY_OF_YEAR)

    private fun isYesterday(c1: Calendar, today: Calendar): Boolean {
        val yesterday = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        return isSameDay(c1, yesterday)
    }

    /**
     * Formats last seen timestamp using `isOnline != false && lastSeenAt within 45s`.
     * Returns Pair(displayText, isOnline).
     */
    fun formatLastSeen(
        dateString: String?,
        context: android.content.Context,
        isOnline: Boolean? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): Pair<String, Boolean> {
        if (dateString.isNullOrEmpty()) {
            return Pair(context.getString(com.example.myapplication.R.string.chat_status_offline), false)
        }
        val date = parseTimestamp(dateString)
            ?: return Pair(LocaleHelper.toEnglishNumbers(dateString), false)

        if (isUserOnline(dateString, isOnline, nowMillis)) {
            return Pair(context.getString(com.example.myapplication.R.string.chat_status_online), true)
        }

        return try {
            val calendar = Calendar.getInstance()
            val today = Calendar.getInstance().apply { timeInMillis = nowMillis }
            calendar.time = date

            val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())
            val formattedTime = LocaleHelper.toEnglishNumbers(timeFmt.format(date))

            val text = when {
                isSameDay(calendar, today) -> {
                    context.getString(com.example.myapplication.R.string.chat_status_last_seen_today, formattedTime)
                }
                isYesterday(calendar, today) -> {
                    context.getString(com.example.myapplication.R.string.chat_status_last_seen_yesterday, formattedTime)
                }
                else -> {
                    val dateFmt = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
                    val formattedDate = LocaleHelper.toEnglishNumbers(dateFmt.format(date))
                    context.getString(
                        com.example.myapplication.R.string.chat_status_last_seen_date,
                        "$formattedDate $formattedTime"
                    )
                }
            }
            Pair(text, false)
        } catch (_: Exception) {
            Pair(LocaleHelper.toEnglishNumbers(dateString), false)
        }
    }
}
