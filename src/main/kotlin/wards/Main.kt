package wards

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import kotlin.system.exitProcess

private const val HELP = """ward-manager: beds, patients and bills

  serve                          open it on http://localhost:8080
  demo                           the same, with a made-up hospital that is forgotten when you stop
  add-staff NAME ward|billing|both    PASSWORD holds the password

  PORT, HOST and DB_PATH can be set too. Set HTTPS=1 behind a web server with a certificate.
"""

fun main(args: Array<String>) {
    val path = System.getenv("DB_PATH") ?: "data/wards.sqlite3"
    when {
        args.contentEquals(arrayOf("serve")) -> serve(load(path))
        args.contentEquals(arrayOf("demo")) -> serve(demo())
        args.size == 3 && args[0] == "add-staff" -> {
            val roles = when (args[2]) { "both" -> Role.entries.toSet(); "ward" -> setOf(Role.WARD); "billing" -> setOf(Role.BILLING); else -> emptySet() }
            try {
                load(path).use { it.addStaff(args[1], roles, System.getenv("PASSWORD").orEmpty()) }
                println("Added ${args[1]}.")
            } catch (e: Refused) {
                System.err.println(e.message)
                exitProcess(1)
            }
        }
        else -> {
            System.err.print(HELP)
            exitProcess(2)
        }
    }
}

private fun load(path: String): Hospital {
    File(path).absoluteFile.parentFile.mkdirs()
    return Hospital(path)
}

private fun serve(hospital: Hospital) {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    println("Open http://localhost:$port")
    embeddedServer(CIO, port = port, host = System.getenv("HOST") ?: "127.0.0.1") { wards(hospital, secure = System.getenv("HTTPS") == "1") }.start(wait = true)
}

/** A clock that can be turned back, to give the demo a past. */
private class Turned(var by: Duration, private val real: Clock = Clock.systemDefaultZone()) : Clock() {
    override fun getZone(): ZoneId = real.zone

    override fun withZone(zone: ZoneId) = Turned(by, real.withZone(zone))

    override fun instant() = real.instant().minus(by)
}

fun demo(): Hospital {
    val clock = Turned(Duration.ofDays(13))
    val hospital = Hospital(":memory:", clock)
    val by = "Wanjiku"
    hospital.addStaff("Wanjiku", Role.entries.toSet(), "demo-password")
    hospital.addStaff("Kevin", setOf(Role.BILLING), "demo-password")
    hospital.addWard("Women's ward", Kind.GENERAL, Money(2_000_00), Takes.WOMEN, 8)
    hospital.addWard("Men's ward", Kind.GENERAL, Money(2_000_00), Takes.MEN, 8)
    hospital.addWard("Children's ward", Kind.GENERAL, Money(2_000_00), Takes.CHILDREN, 6)
    hospital.addWard("Private wing", Kind.PRIVATE, Money(5_000_00), Takes.ANYONE, 4)
    val beds = hospital.beds().groupBy { it.ward.name }
    val adults = LocalDate.now(clock).year - 40
    fun patient(name: String, sex: String, year: Int = adults) = hospital.addPatient(name, sex, "$year-05-17", by)

    val long = hospital.admit(patient("Halima Yusuf", "F"), beds["Women's ward"]!![0].id, by)
    hospital.addCharge(long, "X-ray", Money(1_500_00), "Kevin")
    val home = hospital.admit(patient("Peter Kamau", "M"), beds["Men's ward"]!![4].id, by)
    clock.by = Duration.ofDays(6)
    val moved = hospital.admit(patient("Daniel Otieno", "M"), beds["Men's ward"]!![1].id, by)
    hospital.discharge(home, by)
    hospital.setBed(beds["Men's ward"]!![4].id, BedState.READY, by)
    hospital.pay(home, Money(10_000_00), "M-Pesa", "Kevin")
    hospital.admit(patient("Zuri Achieng", "F", adults + 34), beds["Children's ward"]!![2].id, by)
    clock.by = Duration.ofDays(2)
    hospital.move(moved, beds["Private wing"]!![0].id, by)
    hospital.setBed(beds["Women's ward"]!![7].id, BedState.CLOSED, by)
    clock.by = Duration.ofHours(3)
    hospital.wait(patient("Joseph Mwangi", "M"), Kind.GENERAL, false, by)
    hospital.wait(patient("Rose Njeri", "F"), Kind.PRIVATE, true, by)
    clock.by = Duration.ZERO
    return hospital
}
