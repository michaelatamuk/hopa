package com.hopa.decision.anchor

import java.time.LocalDate

/**
 * The calendar UI strings the graph templates reference, derived from the
 * device date ([now]). Same semantics as `date_context` in
 * `anchor/anchor_replay.py`: pure and locale-independent (weekday and month
 * names come from fixed English lists, never from a locale formatter, so the
 * host's locale cannot drift the selectors). The week starts on Sunday (the
 * calendar's grid).
 */
object AnchorDates {
    private val WEEKDAYS = listOf(
        "Monday",
        "Tuesday",
        "Wednesday",
        "Thursday",
        "Friday",
        "Saturday",
        "Sunday",
    )
    private val MONTHS = listOf(
        "January",
        "February",
        "March",
        "April",
        "May",
        "June",
        "July",
        "August",
        "September",
        "October",
        "November",
        "December",
    )

    fun context(now: LocalDate): Map<String, String> {
        fun cell(day: LocalDate): String =
            "${WEEKDAYS[day.dayOfWeek.value - 1]} ${"%02d".format(day.dayOfMonth)} ${MONTHS[day.monthValue - 1]}"

        // day-view / week-view header desc: "Sunday 29 November 2026" (the phone has no comma)
        fun header(day: LocalDate): String = "${cell(day)} ${day.year}"

        val today = now
        val tomorrow = today.plusDays(1)
        val dayAfter = today.plusDays(2)
        val weekStart = today.minusDays((today.dayOfWeek.value % 7).toLong())
        val weekEnd = weekStart.plusDays(6)
        val nextWeekStart = weekStart.plusDays(7)
        val nextWeekEnd = weekStart.plusDays(13)
        val firstOfMonth = today.withDayOfMonth(1)
        val nextFirst = firstOfMonth.withDayOfMonth(28).plusDays(4).withDayOfMonth(1)
        return mapOf(
            "current_month" to MONTHS[today.monthValue - 1],
            "next_month" to MONTHS[nextFirst.monthValue - 1],
            "prev_month" to MONTHS[firstOfMonth.minusDays(1).monthValue - 1],
            "year" to today.year.toString(),
            "next_month_header" to "${MONTHS[nextFirst.monthValue - 1]} ${nextFirst.year}",
            "first_cell_day" to cell(firstOfMonth),
            "next_first_cell_day" to cell(nextFirst),
            "today" to cell(today),
            "today_prefix" to header(today),
            "tomorrow_prefix" to header(tomorrow),
            "day_after_prefix" to header(dayAfter),
            "week_start_prefix" to header(weekStart),
            "week_end_prefix" to header(weekEnd),
            "next_week_start_prefix" to header(nextWeekStart),
            "next_week_end_prefix" to header(nextWeekEnd),
        )
    }

    /**
     * The text the calendar's date field accepts for the prompt's date:
     * zero-padded MM/DD/YYYY (the device is en-US). The order is the one the
     * prompt says: `2/7/2027` is February 7. Returns null for a date that does
     * not exist, so the anchors never type a guess.
     */
    fun dateInput(raw: String): String? {
        val parts = raw.trim().split(Regex("[/-]"))
        if (parts.size != 3) return null
        val month = parts[0].toIntOrNull() ?: return null
        val day = parts[1].toIntOrNull() ?: return null
        val year = parts[2].toIntOrNull() ?: return null
        val fullYear = if (year < 100) 2000 + year else year
        val date = runCatching { LocalDate.of(fullYear, month, day) }.getOrNull() ?: return null
        return "%02d/%02d/%04d".format(date.monthValue, date.dayOfMonth, date.year)
    }

    private val slash = Regex("""^(\d{1,2})[-/](\d{1,2})[-/](\d{2,4})$""")
    private val monthFirst = Regex("""^([A-Za-z]+)\.?\s+(\d{1,2})(?:st|nd|rd|th)?,?\s+(\d{4})$""")
    private val dayFirst = Regex("""^(\d{1,2})(?:st|nd|rd|th)?\s+([A-Za-z]+)\.?,?\s+(\d{4})$""")
    private val iso = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")

    /**
     * A mission date into a [LocalDate], or null. Formats: M/D/Y or M-D-Y
     * (D/M/Y when the first number is not a month), "Month D, Y" / "Month D Y",
     * "D Month Y", ISO Y-M-D. Month names match the fixed English list by
     * prefix (3+ letters), the same locale-independent convention as
     * `parse_date` in `anchor/anchor_replay.py`.
     */
    fun parseMissionDate(value: String): LocalDate? {
        fun monthIndex(name: String): Int? {
            val lowered = name.lowercase()
            if (lowered.length < 3) return null
            return MONTHS.indexOfFirst { it.lowercase().startsWith(lowered) }.takeIf { it >= 0 }?.plus(1)
        }
        val raw = (value).trim()
        slash.matchEntire(raw)?.let { m ->
            var month = m.groupValues[1].toIntOrNull() ?: return null
            var day = m.groupValues[2].toIntOrNull() ?: return null
            var year = m.groupValues[3].toIntOrNull() ?: return null
            if (year < 100) year += 2000
            if (month !in 1..12 || day !in 1..31) {
                val swap = month
                month = day
                day = swap
            }
            return runCatching { LocalDate.of(year, month, day) }.getOrNull()
        }
        monthFirst.matchEntire(raw)?.let { m ->
            val month = monthIndex(m.groupValues[1]) ?: return null
            val day = m.groupValues[2].toIntOrNull() ?: return null
            val year = m.groupValues[3].toIntOrNull() ?: return null
            return runCatching { LocalDate.of(year, month, day) }.getOrNull()
        }
        dayFirst.matchEntire(raw)?.let { m ->
            val month = monthIndex(m.groupValues[2]) ?: return null
            val day = m.groupValues[1].toIntOrNull() ?: return null
            val year = m.groupValues[3].toIntOrNull() ?: return null
            return runCatching { LocalDate.of(year, month, day) }.getOrNull()
        }
        iso.matchEntire(raw)?.let { m ->
            return runCatching {
                LocalDate.of(
                    m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(),
                    m.groupValues[3].toInt(),
                )
            }.getOrNull()
        }
        return null
    }

    /**
     * Fill the date templating tokens for apps declaring app.json `dates`
     * (Agoda): for each field named in the spec the mission value is parsed
     * and the driver adds `<field>day`, `<field>month`, `<field>monthyear`
     * and `<field>short`, plus `nights` / `nightslabel` for the range.
     * Returns the problems; any problem means the dates are unusable and the
     * turn must be handed to the model. Same semantics as `mission_dates` in
     * `anchor/anchor_replay.py`.
     */
    fun missionDates(spec: DatesSpec, variables: MutableMap<String, String>, today: LocalDate): List<String> {
        val problems = ArrayList<String>()
        val parsed = HashMap<String, LocalDate>()
        for (name in spec.fields) {
            val raw = variables[name] ?: continue
            val date = parseMissionDate(raw)
            if (date == null) {
                problems += "$name '$raw' is not a recognizable date"
                continue
            }
            parsed[name] = date
            variables["${name}day"] = date.dayOfMonth.toString()
            variables["${name}month"] = MONTHS[date.monthValue - 1]
            variables["${name}monthyear"] = "${MONTHS[date.monthValue - 1]} ${date.year}"
            variables["${name}short"] = "${WEEKDAYS[date.dayOfWeek.value - 1].take(3)}, " +
                "${MONTHS[date.monthValue - 1].take(3)} ${date.dayOfMonth}"
        }
        val start = parsed["start"]
        val end = parsed["end"]
        if (start != null && end != null) {
            val nights = java.time.temporal.ChronoUnit.DAYS.between(start, end)
            if (nights < 1) {
                problems += "check-out (${variables["end"]}) must be after check-in (${variables["start"]})"
            } else {
                variables["nights"] = nights.toString()
                variables["nightslabel"] = "$nights night${if (nights == 1L) "" else "s"}"
            }
            if (start.isBefore(today)) {
                problems += "the check-in date ${variables["start"]} is in the past (device date $today)"
            }
        }
        return problems
    }
}
