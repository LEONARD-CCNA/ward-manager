package wards

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BillingTest {
    private val start = LocalDateTime.of(2027, 1, 1, 14, 0)
    private val general = Money(2_000_00)
    private val private = Money(5_000_00)

    private fun stay(from: Long, until: Long?, rate: Money = general, ward: String = if (rate == general) "General" else "Private") =
        Stay(ward, "1", rate, start.plusHours(from), until?.let { start.plusHours(it) })

    private fun bill(vararg stays: Stay, now: Long = 1000) = Billing.bill(stays.toList(), emptyList(), Money(0), start.plusHours(now))

    @Test
    fun `ten days have no discount and eleven have ten percent`() {
        assertEquals(Money(20_000_00), bill(stay(0, 240)).total)
        val eleven = bill(stay(0, 264))
        assertEquals(11, eleven.days)
        assertEquals(Money(2_200_00), eleven.discount)
        assertEquals(Money(19_800_00), eleven.total)
        assertEquals(Money(49_500_00), bill(stay(0, 264, private)).total)
    }

    @Test
    fun `the first day counts however short it is`() {
        assertEquals(1, bill(stay(0, 1)).days)
        assertEquals(1, bill(stay(0, 11)).days) // 14:00 to 01:00, one night
        assertEquals(1, bill(stay(0, 24)).days)
        assertEquals(1, bill(stay(0, null), now = 3).days)
        assertEquals(3, bill(stay(0, null), now = 72).days)
    }

    @Test
    fun `a move is charged by where the patient slept`() {
        val moved = bill(stay(0, 50), stay(50, 120, private)) // two nights, then three
        assertEquals(listOf(Line("General", 2, general), Line("Private", 3, private)), moved.lines)
        assertEquals(Money(19_000_00), moved.total)
        // Two moves in one afternoon leave one night, in the last bed.
        assertEquals(listOf(Line("Private", 1, private)), bill(stay(0, 1), stay(1, 2), stay(2, 24, private)).lines)
        // Came, moved and went on one date: one day, at the last price.
        assertEquals(listOf(Line("Private", 1, private)), bill(stay(0, 1), stay(1, 3, private)).lines)
        // From one bed to another in the same ward stays one line, and still counts towards the discount.
        assertEquals(listOf(Line("General", 12, general)), bill(stay(0, 120), stay(120, 288)).lines)
        assertEquals(Money(21_600_00), bill(stay(0, 120), stay(120, 288)).total)
    }

    @Test
    fun `however the days are cut up, they add up to the nights`() {
        val random = kotlin.random.Random(3)
        repeat(500) {
            val cuts = List(random.nextInt(1, 6)) { random.nextLong(1, 700) }.sorted().distinct()
            val stays = (listOf(0L) + cuts).zipWithNext { a, b -> stay(a, b, if (random.nextBoolean()) general else private) }
            val nights = java.time.temporal.ChronoUnit.DAYS.between(start.toLocalDate(), start.plusHours(cuts.last()).toLocalDate())
            val bill = Billing.bill(stays, emptyList(), Money(0), start.plusHours(cuts.last()))
            assertEquals(maxOf(1, nights), bill.days)
            assertEquals(bill.days > 10, bill.discount.cents > 0)
        }
    }

    @Test
    fun `other charges have no discount, and payments come off`() {
        val bill = Billing.bill(listOf(stay(0, 264)), listOf(Charge("X-ray", Money(1_500_50))), Money(10_000_00), start)
        assertEquals(Money(21_300_50), bill.total)
        assertEquals(Money(11_300_50), bill.due)
        val text = Billing.text("Halima Yusuf", "P-00001", start, start.plusHours(264), bill)
        assertEquals(
            """
            BILL
            Halima Yusuf, P-00001
            1 Jan 2027 to 12 Jan 2027

            General, 11 days at KSh 2,000      KSh 22,000
            10% off for more than 10 days      -KSh 2,200
            X-ray                            KSh 1,500.50
            ---------------------------------------------
            Total                           KSh 21,300.50
            Paid                               KSh 10,000
            To pay                          KSh 11,300.50
            """.trimIndent() + "\n",
            text,
        )
    }

    @Test
    fun `money is read and written as people do`() {
        for ((text, cents) in mapOf("2000" to 200_000L, "2,000" to 200_000L, " KSh 1,500.5 " to 150_050L, "0.05" to 5L)) assertEquals(cents, Money.parse(text).cents)
        for (text in listOf("", "-5", "1.234", "five", "1e3", "12345678901")) assertFailsWith<Refused>(text) { Money.parse(text) }
        assertEquals("KSh 1,234,567", Money(1_234_567_00).toString())
        assertEquals("-KSh 0.05", Money(-5).toString())
        assertEquals(Money(1), Money(5).percent(10)) // half a cent goes up
    }
}
