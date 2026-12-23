// Turns the short expressions the model writes ("next friday", "7:30pm", "tomorrow 9am", "in 90 minutes") into dates, times and
// durations, so the model never computes one. PromptVariant.kt explains them to the model and
// scripts/grammar.py allows only them. Anything else is an IllegalArgumentException with a message for the model.
package io.github.tostapane.hven

import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.DayOfWeek.MONDAY
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.MonthDay
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters.lastDayOfMonth
import java.time.temporal.TemporalAdjusters.nextOrSame
import java.time.temporal.TemporalAdjusters.previousOrSame
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

private val weekday = DayOfWeek.entries.associateBy { it.name.lowercase() }
private val namedDay = Regex("(?:(this|next) )?(${weekday.keys.joinToString("|")})")
private val period = Regex("(this|next) (week|weekend|month)")
private val monthDay = Regex("(\\d{2})-(\\d{2})")
private val isoDate = Regex("\\d{4}-\\d{2}-\\d{2}")
private val clockTime = Regex("(\\d{1,2})(?::(\\d{2}))?(?: ?([ap])\\.?m\\.?)?")

private const val CLOCK = """(\d{1,2}(?::\d{2})?(?: ?[ap]\.?m\.?)?|all day)"""
private val clockFirst = Regex("$CLOCK(?: (.+))?")
private val dayFirst = Regex("(.+?)(?: at)? $CLOCK")
private val spokenUnits = mapOf("h(ou)?rs?" to "h", "min(ute)?s?" to "m", "sec(ond)?s?" to "s", "days?" to "d", "weeks?" to "w", "months?" to "mo")
    .map { (name, unit) -> Regex("(\\d) ?$name\\b") to "$1$unit" }

private fun clean(text: String) = text.trim().lowercase()

// Dates as people write them: "january 6th", "6 jan 2027", "the 5th", "friday the 5th", "friday, 6 january". Each becomes YYYY-MM-DD.
private val months = listOf("jan(?:uary)?", "feb(?:ruary)?", "mar(?:ch)?", "apr(?:il)?", "may", "june?", "july?", "aug(?:ust)?",
    "sept?(?:ember)?", "oct(?:ober)?", "nov(?:ember)?", "dec(?:ember)?")
private val monthName = months.joinToString("|")
private val dayName = "(?:(${weekday.keys.joinToString("|")}),? (?:the )?)?"
private const val DAY = """(\d{1,2})(?:st|nd|rd|th)?"""
private val written = listOf(
    Regex("""\b$dayName($monthName) (?:the )?$DAY(?:,? (\d{4}))?(?![\d:]| ?[ap]\.?m)"""), // month first
    Regex("""\b$dayName(?:the )?$DAY (?:of )?($monthName)\b(?:,? (\d{4}))?(?![\d:])"""), // day first
    Regex("""\b$dayName(?:the )?(\d{1,2})(?:st|nd|rd|th)\b"""), // only the day
)

private fun natural(text: String, today: LocalDate): String {
    val tonight = if ("midnight" in clean(text)) "tomorrow" else "today" // tonight's midnight starts tomorrow
    val words = clean(text).replace(Regex("^(on|the evening of) "), "").replace(Regex("\\btonight\\b"), tonight)
        .replace(Regex("\\bnoon\\b"), "12:00").replace(Regex("\\bmidnight\\b"), "00:00")
    for ((kind, pattern) in written.withIndex()) {
        val found = pattern.find(words) ?: continue
        val (name, a, b, year) = found.groupValues.drop(1) + List(4) { "" }
        val month = if (kind == 2) null else months.indexOfFirst { Regex(it).matches(if (kind == 0) a else b) } + 1
        val day = (if (kind == 0) b else a).toInt()
        val candidates = if (month == null) (0L..12L).mapNotNull { runCatching { today.plusMonths(it).withDayOfMonth(1).withDayOfMonth(day) }.getOrNull() }
            else (if (year.isEmpty()) (0..8).map { today.year + it } else listOf(year.toInt())).mapNotNull { runCatching { LocalDate.of(it, month, day) }.getOrNull() }
        val date = (if (year.isEmpty()) candidates.firstOrNull { it >= today } else candidates.firstOrNull()) ?: return words
        require(name.isEmpty() || date.dayOfWeek == weekday.getValue(name)) { "${dayText(date)} isn't a ${name.replaceFirstChar(Char::uppercase)}. Which day does the user mean?" }
        return words.replaceRange(found.range, date.toString()).replace(Regex("(?<=\\S) on (?=\\d{4}-)"), " ").replace(Regex(",(?= )"), "")
    }
    return words
}

// What one "when" says: a delay, or a date, a time or both. Every tool decides which of them it needs.
class When(val date: LocalDate? = null, val time: LocalTime? = null, val allDay: Boolean = false, val delay: Duration? = null)

// "tomorrow 9am", "9am tomorrow", "friday at 19:30", "friday", "9am", "friday all day", "in 90 minutes" or "in 2 days 9am".
fun resolveWhen(text: String, today: LocalDate): When {
    val short = natural(text, today).replace(Regex("^in an? "), "in 1 ").replace(" and ", " ")
    val words = spokenUnits.fold(short) { result, (name, unit) -> result.replace(name, unit) }
    val delay = words.removePrefix("in ")
    if (delay != words && amounts(delay, "h|m|s") != null) return When(delay = resolveDuration(delay))
    val (day, clock) = clockFirst.matchEntire(words)?.let { it.groupValues[2] to it.groupValues[1] }
        ?: dayFirst.matchEntire(words)?.let { it.groupValues[1] to it.groupValues[2] } ?: (words to "")
    return When(
        date = if (day.isEmpty() && clock.isNotEmpty()) null else resolveDate(day.replace(Regex("^in (?=\\d)"), "+"), today),
        time = if (clock.isEmpty() || clock == "all day") null else resolveTime(clock), allDay = clock == "all day",
    )
}

// One date. "friday" is the first one from today on, "this friday" is in this Monday-Sunday week even if it is
// over, "next friday" is in the week after. "12-25" is the next one from today on.
fun resolveDate(text: String, today: LocalDate): LocalDate {
    val words = natural(text, today)
    require(!period.matches(words)) { "'$text' is more than one day. Give one date." }
    return try {
        when {
            words == "today" -> today
            words == "tomorrow" -> today.plusDays(1)
            words == "yesterday" -> today.minusDays(1)
            namedDay.matches(words) -> {
                val (which, name) = namedDay.matchEntire(words)!!.destructured
                val from = if (which.isEmpty()) today else monday(today, next = which == "next")
                from.with(nextOrSame(weekday.getValue(name)))
            }
            words.startsWith("+") || words.startsWith("-") -> resolveShift(words).let {
                require(it.minutes == 0L) { "Give the date in days, weeks or months, e.g. +2d." }
                today.plusMonths(it.months).plusDays(it.days)
            }
            monthDay.matches(words) -> {
                val (month, day) = monthDay.matchEntire(words)!!.destructured
                val date = MonthDay.of(month.toInt(), day.toInt())
                // Two leap years can be eight years apart.
                (0..8).map { today.year + it }.filter(date::isValidYear).map(date::atYear).first { it >= today }
            }
            isoDate.matches(words) -> LocalDate.parse(words)
            else -> null
        }
    } catch (e: DateTimeException) {
        null
    } ?: throw IllegalArgumentException("Can't read the date '$text'. Use e.g. tomorrow, friday, next friday, +2w, 12-25 or 2027-03-15.")
}

// A period such as "next week", from its first through its last day, or a single date.
fun resolveDates(text: String, today: LocalDate): ClosedRange<LocalDate> {
    val (which, unit) = period.matchEntire(clean(text))?.destructured ?: return resolveDate(text, today).let { it..it }
    val next = which == "next"
    val monday = monday(today, next)
    return when (unit) {
        "week" -> monday..monday.plusDays(6)
        "weekend" -> monday.plusDays(5)..monday.plusDays(6)
        else -> today.withDayOfMonth(1).plusMonths(if (next) 1 else 0).let { it..it.with(lastDayOfMonth()) }
    }
}

private fun monday(today: LocalDate, next: Boolean) = today.with(previousOrSame(MONDAY)).plusWeeks(if (next) 1 else 0)

// "19:30", "7:30pm" or "7pm". A bare "7" could be morning or evening.
fun resolveTime(text: String): LocalTime {
    if (clean(text) == "noon") return LocalTime.NOON
    if (clean(text) == "midnight") return LocalTime.MIDNIGHT
    val (hour, minute, half) = clockTime.matchEntire(clean(text))?.destructured ?: throw badTime(text)
    require(half.isNotEmpty() || minute.isNotEmpty()) { "Is '$text' in the morning or in the evening? Use e.g. ${text}am or ${text}pm." }
    val hours = hour.toInt()
    val minutes = minute.ifEmpty { "0" }.toInt()
    if (minutes > 59 || hours !in if (half.isEmpty()) 0..23 else 1..12) throw badTime(text)
    return LocalTime.of(if (half.isEmpty()) hours else hours % 12 + if (half == "p") 12 else 0, minutes)
}

private fun badTime(text: String) = IllegalArgumentException("Can't read the time '$text'. Use e.g. 7:30pm or 19:30.")

// "1h30m", "45m" or "90s". Always more than zero.
fun resolveDuration(text: String): Duration {
    val amounts = amounts(clean(text), "h|m|s")
    require(amounts != null && amounts.values.any { it > 0 }) { "Can't read the duration '$text'. Use e.g. 1h30m, 45m or 90s." }
    return Duration.ofHours(amounts["h"] ?: 0).plusMinutes(amounts["m"] ?: 0).plusSeconds(amounts["s"] ?: 0)
}

// How far to move something: whole calendar days and months, then minutes on the clock.
internal data class Shift(val months: Long, val days: Long, val minutes: Long)

// "+2w", "-30m", "+1d2h" or "+1mo": m is minutes, mo is months.
internal fun resolveShift(text: String): Shift {
    val words = clean(text)
    val amounts = if (words.startsWith("+") || words.startsWith("-")) amounts(words.drop(1), "mo|w|d|h|m") else null
    require(amounts != null) { "Can't read '$text'. Use e.g. +2d, +3w, -2mo, +1h or -30m." }
    val sign = if (words.first() == '-') -1 else 1
    fun of(unit: String) = sign * (amounts[unit] ?: 0)
    return Shift(of("mo"), of("w") * 7 + of("d"), of("h") * 60 + of("m"))
}

// "1h30m" → h: 1, m: 30. Null if there is anything else, or a unit twice.
private fun amounts(text: String, units: String): Map<String, Long>? {
    if (!Regex("\\d{1,4}($units)( ?\\d{1,4}($units))*").matches(text)) return null
    val parts = Regex("(\\d+)($units)").findAll(text).map { it.groupValues[2] to it.groupValues[1].toLong() }.toList()
    return parts.toMap().takeIf { it.size == parts.size }
}

// The weekdays in a call, in order. Null if the call has none, empty if it asks to stop repeating.
fun weekdays(args: JsonObject): Set<DayOfWeek>? = args["days"]?.jsonArray?.flatMap {
    when (val name = it.jsonPrimitive.content) {
        "daily" -> DayOfWeek.entries
        "weekdays" -> DayOfWeek.entries.take(5)
        "weekends" -> DayOfWeek.entries.drop(5)
        else -> listOf(weekday.getValue(name))
    }
}?.toSortedSet()

// An optional text argument.
fun JsonObject.find(key: String) = get(key)?.jsonPrimitive?.content

// "Friday 2026-12-18"
fun dayText(date: LocalDate) = "${date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} $date"
