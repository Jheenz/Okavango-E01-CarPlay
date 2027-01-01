package com.coorlay.coolray

import android.content.Context
import android.content.SharedPreferences
import java.util.Calendar

internal object DayNightMode {
    const val MODE = "carPlayDayNightMode"
    const val DAY_START = "carPlayDayStart"
    const val NIGHT_START = "carPlayNightStart"
    const val DEFAULT_DAY_START = "07:00"
    const val DEFAULT_NIGHT_START = "19:00"

    fun night(context: Context, prefs: SharedPreferences, now: Calendar = Calendar.getInstance()): Boolean =
        when (prefs.getString(MODE, "auto")) {
            "day" -> false
            "night" -> true
            "scheduled" -> scheduled(
                now,
                minutes(prefs.getString(DAY_START, DEFAULT_DAY_START)),
                minutes(prefs.getString(NIGHT_START, DEFAULT_NIGHT_START)),
            )
            else -> factoryNight(context, now)
        }

    fun parseTime(value: String?): String =
        value?.trim()
            ?.takeIf { it.matches(Regex("^([01]\\d|2[0-3]):[0-5]\\d$")) }
            ?: DEFAULT_DAY_START

    internal fun scheduled(now: Calendar, dayMinute: Int, nightMinute: Int): Boolean {
        val current = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return if (nightMinute > dayMinute) {
            current < dayMinute || current >= nightMinute
        } else {
            current < dayMinute && current >= nightMinute
        }
    }

    private fun minutes(value: String?): Int {
        val parts = parseTime(value).split(":")
        return parts[0].toInt() * 60 + parts[1].toInt()
    }

    private fun factoryNight(context: Context, fallback: Calendar): Boolean {
        val uiMode = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return when (uiMode) {
            android.content.res.Configuration.UI_MODE_NIGHT_YES -> true
            android.content.res.Configuration.UI_MODE_NIGHT_NO -> false
            else -> {
                val hour = fallback.get(Calendar.HOUR_OF_DAY)
                hour < 7 || hour >= 19
            }
        }
    }
}
