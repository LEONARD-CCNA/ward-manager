package wards

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/** Money in cents, so that nothing is ever rounded by accident. */
@JvmInline
value class Money(val cents: Long) : Comparable<Money> {
    operator fun plus(other: Money) = Money(cents + other.cents)

    operator fun minus(other: Money) = Money(cents - other.cents)

    operator fun times(count: Long) = Money(cents * count)

    override fun compareTo(other: Money) = cents.compareTo(other.cents)

    /** A share of this, rounded to the nearest cent, half a cent upwards. */
    fun percent(share: Int) = Money((cents * share + 50) / 100)

    override fun toString(): String {
        val whole = "%,d".format(java.util.Locale.ROOT, kotlin.math.abs(cents) / 100)
        val rest = kotlin.math.abs(cents) % 100
        return (if (cents < 0) "-" else "") + "KSh " + whole + if (rest == 0L) "" else ".%02d".format(rest)
    }

    companion object {
        /** Reads what a person types: 2000, 2,000 or 2000.50. */
        fun parse(text: String): Money {
            val clean = text.trim().removePrefix("KSh").trim().replace(",", "")
            if (!Regex("""\d{1,9}(\.\d{1,2})?""").matches(clean)) throw Refused("\"$text\" is not an amount, such as 1500 or 1500.50.")
            val (whole, cents) = (clean.split('.') + "0").let { it[0] to it[1].padEnd(2, '0') }
            return Money(whole.toLong() * 100 + cents.toLong())
        }
    }
}

/** Something a person asked for that can't be done. The message is for them. */
class Refused(message: String) : Exception(message)

/** Time in one bed. The price is the one the ward had when the patient came to it. */
data class Stay(val ward: String, val bed: String, val rate: Money, val from: LocalDateTime, val until: LocalDateTime?)

data class Charge(val what: String, val amount: Money)

data class Line(val what: String, val days: Long, val rate: Money) {
    val amount get() = rate * days
}

data class Bill(val lines: List<Line>, val charges: List<Charge>, val paid: Money, val discountAfter: Int, val discountPercent: Int) {
    val days = lines.sumOf { it.days }
    val beds = lines.fold(Money(0)) { sum, line -> sum + line.amount }
    val discount = if (days > discountAfter) beds.percent(discountPercent) else Money(0)
    val extras = charges.fold(Money(0)) { sum, charge -> sum + charge.amount }
    val total = beds - discount + extras
    val due = total - paid
}

object Billing {
    const val DISCOUNT_AFTER = 10
    const val DISCOUNT_PERCENT = 10

    /**
     * A day is charged for each night, at the price of the ward that the patient slept in. Someone who comes and goes on
     * one date is charged one day. That way a move at noon never makes one day cost twice.
     */
    fun bill(stays: List<Stay>, charges: List<Charge>, paid: Money, now: LocalDateTime): Bill {
        val lines = mutableListOf<Line>()
        for ((stay, night) in nights(stays, now)) {
            val last = lines.lastOrNull()
            if (last != null && last.what == stay.ward && last.rate == stay.rate) {
                lines[lines.lastIndex] = last.copy(days = last.days + night)
            } else {
                lines += Line(stay.ward, night, stay.rate)
            }
        }
        return Bill(lines, charges, paid, DISCOUNT_AFTER, DISCOUNT_PERCENT)
    }

    private fun nights(stays: List<Stay>, now: LocalDateTime): List<Pair<Stay, Long>> {
        val counted = stays.sortedBy { it.from }.map { it to between(it.from.toLocalDate(), (it.until ?: now).toLocalDate()) }.filter { it.second > 0 }
        return counted.ifEmpty { listOf(stays.maxBy { it.from } to 1L) }
    }

    private fun between(from: LocalDate, until: LocalDate) = ChronoUnit.DAYS.between(from, until)

    /** The bill as a text file, to print or to keep. */
    fun text(patient: String, number: String, from: LocalDateTime, until: LocalDateTime?, bill: Bill): String {
        val rows = mutableListOf<Pair<String, String>>()
        for (line in bill.lines) rows += "${line.what}, ${days(line.days)} at ${line.rate}" to line.amount.toString()
        if (bill.discount.cents > 0) rows += "${bill.discountPercent}% off for more than ${bill.discountAfter} days" to (Money(0) - bill.discount).toString()
        for (charge in bill.charges) rows += charge.what to charge.amount.toString()
        val width = rows.maxOf { it.first.length }.coerceAtLeast(30)
        val right = (rows.map { it.second } + bill.total.toString()).maxOf { it.length }

        fun row(what: String, amount: String) = what.padEnd(width) + "  " + amount.padStart(right)
        return buildList {
            add("BILL")
            add("$patient, $number")
            add("${date(from)} to ${until?.let(::date) ?: "today, not discharged yet"}")
            add("")
            rows.forEach { add(row(it.first, it.second)) }
            add("-".repeat(width + 2 + right))
            add(row("Total", bill.total.toString()))
            add(row("Paid", bill.paid.toString()))
            add(row("To pay", bill.due.toString()))
        }.joinToString("\n", postfix = "\n")
    }
}

fun days(count: Long) = if (count == 1L) "1 day" else "$count days"

fun date(at: LocalDateTime): String = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.ENGLISH).format(at)
