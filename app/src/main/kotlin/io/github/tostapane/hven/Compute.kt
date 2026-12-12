// The computation tools: calculate, days_until, convert and time_in. Plain functions of their arguments and the
// current time, so they also run for real in benchmarks. A request that could mean two things is an error.
package io.github.tostapane.hven

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.DateTimeException
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlinx.serialization.json.*

object Compute {
    fun run(call: ToolCall, now: ZonedDateTime): ToolResult.Finished = try {
        val args = call.args
        ToolResult.Success(when (call.name) {
            "calculate" -> args.text("expression").let { "$it = ${show(Expression(it).value(), 6)}" }
            "days_until" -> daysUntil(LocalDate.parse(args.text("date")), now.toLocalDate())
            "convert" -> convert(BigDecimal(args.text("value")), args.text("from_unit"), args.text("to_unit"))
            else -> timeIn(args.text("place").trim(), args["at"]?.let { LocalTime.parse(it.jsonPrimitive.content) },
                args["from"]?.jsonPrimitive?.content?.trim() ?: HERE, now)
        })
    } catch (e: DateTimeException) {
        ToolResult.Error("Invalid date or time.")
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid request.")
    }

    // Rounds to some decimals, or to 6 significant digits below 1. No trailing zeros: "28.2", "0.004929".
    private fun show(x: BigDecimal, decimals: Int): String {
        val rounded = if (x.abs() >= BigDecimal.ONE) x.setScale(decimals, RoundingMode.HALF_UP)
            else x.round(MathContext(6, RoundingMode.HALF_UP))
        return rounded.stripTrailingZeros().toPlainString()
    }

    private fun day(date: LocalDate) = "${date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} $date"

    private fun daysUntil(date: LocalDate, today: LocalDate): String {
        val days = ChronoUnit.DAYS.between(today, date)
        val count = if (abs(days) == 1L) "1 day" else "${abs(days)} days"
        return when {
            days == 0L -> "${day(date)} is today."
            days > 0 -> "$count until ${day(date)}."
            else -> "${day(date)} was $count ago."
        }
    }

    // Each unit in its kind's base unit. Cups, pints and gallons are US.
    private val units = listOf(
        mapOf("mm" to "0.001", "cm" to "0.01", "m" to "1", "km" to "1000", "in" to "0.0254", "ft" to "0.3048", "yd" to "0.9144", "mi" to "1609.344"),
        mapOf("g" to "1", "kg" to "1000", "oz" to "28.349523125", "lb" to "453.59237"),
        mapOf("ml" to "1", "l" to "1000", "tsp" to "4.92892159375", "tbsp" to "14.78676478125", "floz" to "29.5735295625",
            "cup" to "236.5882365", "pt" to "473.176473", "gal" to "3785.411784"),
        mapOf("kmh" to "1", "mph" to "1.609344"),
    )

    private fun convert(value: BigDecimal, from: String, to: String): String {
        val given = value.stripTrailingZeros().toPlainString()
        if (from == to) return "$given $from = $given $to"
        val offset = BigDecimal(32)
        val result = when {
            from == "celsius" && to == "fahrenheit" -> value * BigDecimal("1.8") + offset
            from == "fahrenheit" && to == "celsius" -> (value - offset).divide(BigDecimal("1.8"), MathContext.DECIMAL128)
            else -> {
                val kind = units.find { from in it && to in it }
                require(kind != null) { "Can't convert $from to $to: they measure different things." }
                (value * BigDecimal(kind[from])).divide(BigDecimal(kind[to]), MathContext.DECIMAL128)
            }
        }
        return "$given $from = ${show(result, 2)} $to"
    }

    private const val HERE = "here"

    private fun isHere(place: String) = place.lowercase() == HERE

    private fun zone(place: String, now: ZonedDateTime) = if (isHere(place)) now.zone else zoneOf(place)

    // The time in a place: now, or when the clocks in from (by default here) show at, on today's date there.
    // When the clocks go back, a time can happen twice: both answers.
    private fun timeIn(place: String, at: LocalTime?, from: String, now: ZonedDateTime): String {
        val zone = zone(place, now)
        if (at == null) {
            require(isHere(from)) { "Give at, the time in $from." }
            return "$place ($zone): ${there(now, zone, HERE)}."
        }
        val source = zone(from, now)
        val local = now.withZoneSameInstant(source).toLocalDate().atTime(at)
        val offsets = source.rules.getValidOffsets(local)
        val where = if (isHere(from)) HERE else "in $from"
        require(offsets.isNotEmpty()) { "$at doesn't exist $where today: the clocks go forward." }
        val date = if (isHere(from)) "$at here today" else "$at in $from on ${day(local.toLocalDate())}"
        return offsets.mapIndexed { i, offset ->
            val time = if (offsets.size == 1) "" else if (i == 0) ", the first time" else ", the second time (the clocks go back)"
            "$place ($zone): ${there(ZonedDateTime.ofLocal(local, source, offset), zone, from)}, when it is $date$time."
        }.joinToString("\n")
    }

    // "Saturday 2026-12-12 17:30, 17 h ahead of here"
    private fun there(time: ZonedDateTime, zone: ZoneId, from: String): String {
        val there = time.withZoneSameInstant(zone)
        val gap = Duration.ofSeconds((there.offset.totalSeconds - time.offset.totalSeconds).toLong())
        val size = gap.abs().let { "${it.toHours()} h" + if (it.toMinutes() % 60 == 0L) "" else " ${it.toMinutes() % 60} min" }
        val difference = if (gap.isZero) "same time as $from" else size + if (gap.isNegative) " behind $from" else " ahead of $from"
        return "${day(there.toLocalDate())} ${there.toLocalTime().truncatedTo(ChronoUnit.MINUTES)}, $difference"
    }
}

// An exact value, so 1 / 3 * 3 is 1. Rounded only once, when the whole expression is done.
private class Fraction(val top: BigDecimal, val bottom: BigDecimal = BigDecimal.ONE) {
    operator fun plus(other: Fraction) = Fraction(top * other.bottom + other.top * bottom, bottom * other.bottom)
    operator fun minus(other: Fraction) = this + -other
    operator fun times(other: Fraction) = Fraction(top * other.top, bottom * other.bottom)
    operator fun div(other: Fraction) = Fraction(top * other.bottom, bottom * other.top)
    operator fun unaryMinus() = Fraction(-top, bottom)

    // An expression has at most 100 digits, so 150 keep every whole result exact.
    fun round(): BigDecimal = top.divide(bottom, MathContext(150, RoundingMode.HALF_UP))
}

// + - * / ( ) and %, which means percent. "100 + 15%" is refused: it could mean 115 or 100.15.
private class Expression(private val text: String) {
    private var pos = 0
    private var depth = 0
    private var percent = false // the last term was only a percentage

    fun value(): BigDecimal {
        require(text.length <= 100) { "The expression is too long." }
        val result = sum()
        require(pos == text.length) { "Can't compute '$text'. Use only numbers without commas, + - * / ( ) and % for percent." }
        return result.round()
    }

    private fun take(symbol: Char): Boolean {
        while (text.getOrNull(pos) == ' ') pos++
        return (text.getOrNull(pos) == symbol).also { if (it) pos++ }
    }

    private fun sum(): Fraction {
        var total = product()
        while (true) {
            val minus = take('-')
            if (!minus && !take('+')) return total
            val next = product()
            require(!percent) { "Unclear percentage. For 15% more than 100 write 100 * 1.15." }
            total = if (minus) total - next else total + next
        }
    }

    private fun product(): Fraction {
        var total = factor()
        while (true) {
            val divide = take('/')
            if (!divide && !take('*')) return total
            val next = factor()
            percent = false
            require(!divide || next.top.signum() != 0) { "Can't divide by zero." }
            total = if (divide) total / next else total * next
        }
    }

    private fun factor(): Fraction {
        if (take('-')) return -factor()
        val value = if (take('(')) {
            require(++depth <= 10) { "Too many nested brackets." }
            sum().also {
                depth--
                require(take(')')) { "A bracket isn't closed in '$text'." }
            }
        } else {
            percent = false
            val number = Regex("""\d+(\.\d+)?|\.\d+""").matchAt(text, pos)
            require(number != null) { "Can't compute '$text'. Use only numbers without commas, + - * / ( ) and % for percent." }
            pos = number.range.last + 1
            Fraction(BigDecimal(number.value))
        }
        if (!take('%')) return value
        percent = true
        return value / Fraction(BigDecimal(100))
    }
}
