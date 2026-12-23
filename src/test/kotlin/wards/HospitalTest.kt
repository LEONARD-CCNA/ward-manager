package wards

import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Hands(var at: Instant = Instant.parse("2027-01-01T11:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneId.of("Africa/Nairobi")

    override fun withZone(zone: ZoneId) = this

    override fun instant() = at

    fun pass(time: Duration) {
        at += time
    }
}

class HospitalTest {
    private val clock = Hands()
    private val hospital = Hospital(":memory:", clock)
    private val women = hospital.addWard("Women's", Kind.GENERAL, Money(2_000_00), Takes.WOMEN, 2)
    private val beds get() = hospital.beds()

    init {
        hospital.addWard("Children's", Kind.GENERAL, Money(2_000_00), Takes.CHILDREN, 1)
        hospital.addWard("Private", Kind.PRIVATE, Money(5_000_00), Takes.ANYONE, 1)
    }

    @AfterTest
    fun close() = hospital.close()

    private fun patient(name: String, sex: String = "F", born: String = "1980-02-03") = hospital.addPatient(name, sex, born, "Nurse")

    private fun refused(work: () -> Unit) = assertFailsWith<Refused> { work() }.message

    private fun bed(ward: String, label: String = "1") = beds.first { it.ward.name == ward && it.label == label }

    @Test
    fun `from the door to the bill`() {
        val admission = hospital.admit(patient("Halima"), bed("Women's").id, "Nurse")
        assertEquals("Women's, bed 1 was taken by Halima.", refused { hospital.admit(patient("Rose"), bed("Women's").id, "Nurse") })
        clock.pass(Duration.ofDays(4))
        hospital.move(admission, bed("Private").id, "Nurse")
        assertEquals(BedState.CLEANING, bed("Women's").state)
        clock.pass(Duration.ofDays(8))
        hospital.addCharge(admission, "X-ray", Money(1_500_00), "Clerk")
        hospital.pay(admission, Money(40_000_00), "cash", "Clerk")
        hospital.discharge(admission, "Nurse")
        clock.pass(Duration.ofDays(30)) // the bill stops when the patient goes
        val bill = hospital.bill(hospital.admission(admission))
        assertEquals(Money((4 * 2_000_00L + 8 * 5_000_00L) * 9 / 10 + 1_500_00), bill.total)
        assertEquals(listOf(Money(4_700_00)), hospital.owing().map { it.second })
        assertEquals("Only KSh 4,700 is left to pay.", refused { hospital.pay(admission, Money(4_700_01), "cash", "Clerk") })
        hospital.pay(admission, Money(4_700_00), "M-Pesa", "Clerk")
        assertEquals(emptyList(), hospital.owing())
        assertEquals("Halima has gone home already.", refused { hospital.discharge(admission, "Nurse") })
        assertEquals("Halima paid KSh 4,700", hospital.events().first().what)
    }

    @Test
    fun `a new price does not change what was agreed`() {
        val admission = hospital.admit(patient("Halima"), bed("Women's").id, "Nurse")
        clock.pass(Duration.ofDays(2))
        hospital.setRate(women, Money(9_000_00), "Clerk")
        assertEquals(Money(4_000_00), hospital.bill(hospital.admission(admission)).total)
        val later = hospital.admit(patient("Rose"), bed("Women's", "2").id, "Nurse")
        assertEquals(Money(9_000_00), hospital.bill(hospital.admission(later)).total)
    }

    @Test
    fun `a bed has to be clean, in use and right for the patient`() {
        val first = hospital.admit(patient("Halima"), bed("Women's").id, "Nurse")
        assertEquals("Women's, bed 1 has a patient in it.", refused { hospital.setBed(bed("Women's").id, BedState.CLOSED, "Nurse") })
        hospital.discharge(first, "Nurse")
        assertEquals("Women's, bed 1 has not been cleaned yet.", refused { hospital.admit(patient("Rose"), bed("Women's").id, "Nurse") })
        hospital.setBed(bed("Women's").id, BedState.CLOSED, "Nurse")
        assertEquals("Women's, bed 1 is out of use.", refused { hospital.admit(patient("Ruth"), bed("Women's").id, "Nurse") })
        hospital.setBed(bed("Women's").id, BedState.READY, "Nurse")
        assertEquals("Women's is for women.", refused { hospital.admit(patient("Peter", "M"), bed("Women's").id, "Nurse") })
        assertEquals("Women's is for women.", refused { hospital.admit(patient("Zuri", "F", "2020-01-01"), bed("Women's").id, "Nurse") })
        assertEquals("Children's is for children under 13.", refused { hospital.admit(patient("Mary", "F", "2014-01-01"), bed("Children's").id, "Nurse") }) // 13 today
        hospital.admit(patient("Joy", "F", "2014-01-02"), bed("Children's").id, "Nurse") // 13 tomorrow
    }

    @Test
    fun `nobody is in two beds`() {
        val halima = patient("Halima")
        hospital.admit(halima, bed("Women's").id, "Nurse")
        assertEquals("Halima is in a bed already.", refused { hospital.admit(halima, bed("Women's", "2").id, "Nurse") })
        assertEquals("Halima is in a bed already.", refused { hospital.wait(halima, Kind.PRIVATE, false, "Nurse") })
        assertTrue(bed("Women's", "2").free)
    }

    @Test
    fun `urgent patients go first, then those who waited longest`() {
        val (rose, ruth, peter, zuri) = listOf(patient("Rose"), patient("Ruth"), patient("Peter", "M"), patient("Zuri", "F", "2022-01-01"))
        for ((who, urgent) in listOf(peter to false, rose to false, zuri to true, ruth to true)) {
            hospital.wait(who, Kind.GENERAL, urgent, "Nurse")
            clock.pass(Duration.ofMinutes(5))
        }
        assertEquals(listOf("Zuri", "Ruth", "Peter", "Rose"), hospital.waiting().map { it.patient.name })
        assertEquals("Ruth", hospital.nextFor(bed("Women's"))?.patient?.name)
        assertEquals("Zuri", hospital.nextFor(bed("Children's"))?.patient?.name)
        assertNull(hospital.nextFor(bed("Private")))
        hospital.wait(ruth, Kind.PRIVATE, false, "Nurse") // she changes her mind and keeps her place in time
        assertEquals("Rose", hospital.nextFor(bed("Women's"))?.patient?.name)
        assertEquals("Ruth", hospital.nextFor(bed("Private"))?.patient?.name)
        hospital.admit(rose, bed("Women's").id, "Nurse")
        assertEquals(listOf("Zuri", "Peter", "Ruth"), hospital.waiting().map { it.patient.name })
    }

    @Test
    fun `when twenty people press at once, one gets the bed`() {
        val file = Files.createTempDirectory("wards").resolve("db.sqlite3").toString()
        val halves = List(2) { Hospital(file, clock) } // as if two copies of the program were running
        halves[0].addWard("Ward", Kind.GENERAL, Money(2_000_00), Takes.ANYONE, 1)
        val people = List(20) { halves[0].addPatient("Patient $it", "F", "1980-01-01", "Nurse") }
        val bed = halves[0].beds().single().id
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(20)
        val results = people.mapIndexed { i, person ->
            pool.submit<Boolean> {
                gate.await()
                runCatching { halves[i % 2].admit(person, bed, "Nurse") }.onFailure { if (it !is Refused) throw it }.isSuccess
            }
        }
        gate.countDown()
        assertEquals(1, results.count { it.get() })
        pool.shutdown()
        assertNotNull(halves[1].beds().single().patient)
        halves.forEach { it.close() }
    }

    @Test
    fun `mistakes change nothing`() {
        val before = hospital.events().size
        assertEquals("There is a ward called Women's already.", refused { hospital.addWard("Women's", Kind.GENERAL, Money(1), Takes.ANYONE, 1) })
        assertEquals("Give the patient a name.", refused { patient("  ") })
        assertEquals("Give a date of birth that is in the past.", refused { patient("X", born = "2099-01-01") })
        assertEquals("There is no such bed.", refused { hospital.admit(patient("Ann"), 999, "Nurse") })
        assertEquals(listOf("Registered Ann"), hospital.events().dropLast(before).map { it.what })
    }

    @Test
    fun `signing in`() {
        hospital.addStaff("Wanjiku", setOf(Role.WARD), "long-enough")
        assertEquals(Staff("Wanjiku", setOf(Role.WARD)), hospital.signIn("Wanjiku ", "long-enough"))
        assertNull(hospital.signIn("Wanjiku", "long-enougH"))
        assertNull(hospital.signIn("Nobody", "long-enough"))
        assertEquals("Choose a password of 10 characters or more.", refused { hospital.addStaff("Kevin", setOf(Role.WARD), "short") })
    }

    @Test
    fun `finding patients`() {
        val id = patient("Halima Yusuf")
        patient("Rose %")
        assertEquals(listOf(id), hospital.patients("yus").map { it.id })
        assertEquals(listOf(id), hospital.patients(hospital.patient(id).number).map { it.id })
        assertEquals(listOf("Rose %"), hospital.patients("%").map { it.name })
        assertEquals(2, hospital.patients("").size)
    }
}
