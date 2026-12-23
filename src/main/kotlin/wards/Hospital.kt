package wards

import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period
import java.time.temporal.ChronoUnit
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

enum class Kind { GENERAL, PRIVATE }

enum class Takes(val words: String) { ANYONE("anyone"), WOMEN("women"), MEN("men"), CHILDREN("children under 13") }

enum class BedState { READY, CLEANING, CLOSED }

enum class Role { WARD, BILLING }

data class Ward(val id: Long, val name: String, val kind: Kind, val rate: Money, val takes: Takes)

data class Bed(val id: Long, val ward: Ward, val label: String, val state: BedState, val patient: Occupant?) {
    val free get() = patient == null && state == BedState.READY
    val name get() = "${ward.name}, bed $label"
}

data class Occupant(val admission: Long, val name: String, val since: LocalDateTime)

data class Patient(val id: Long, val name: String, val sex: Char, val born: LocalDate) {
    val number get() = "P-%05d".format(id)

    fun age(on: LocalDate) = Period.between(born, on).years
}

data class Admission(val id: Long, val patient: Patient, val from: LocalDateTime, val until: LocalDateTime?, val bed: Bed?, val stays: List<Stay>)

data class Waiting(val patient: Patient, val kind: Kind, val urgent: Boolean, val since: LocalDateTime)

data class Payment(val amount: Money, val method: String, val at: LocalDateTime, val by: String)

data class Staff(val name: String, val roles: Set<Role>)

data class Event(val at: LocalDateTime, val by: String, val what: String)

private const val CHILD_UNDER = 13

private val SCHEMA = """
    PRAGMA busy_timeout = 5000;
    PRAGMA journal_mode = WAL;
    PRAGMA foreign_keys = ON;
    CREATE TABLE IF NOT EXISTS ward (id INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE, kind TEXT NOT NULL, rate INTEGER NOT NULL CHECK (rate > 0), takes TEXT NOT NULL) STRICT;
    CREATE TABLE IF NOT EXISTS bed (id INTEGER PRIMARY KEY, ward INTEGER NOT NULL REFERENCES ward, label TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'READY', UNIQUE (ward, label)) STRICT;
    CREATE TABLE IF NOT EXISTS patient (id INTEGER PRIMARY KEY, name TEXT NOT NULL, sex TEXT NOT NULL CHECK (sex IN ('F', 'M')), born TEXT NOT NULL) STRICT;
    CREATE TABLE IF NOT EXISTS admission (id INTEGER PRIMARY KEY, patient INTEGER NOT NULL REFERENCES patient, came TEXT NOT NULL, went TEXT) STRICT;
    CREATE UNIQUE INDEX IF NOT EXISTS one_admission_each ON admission (patient) WHERE went IS NULL;
    CREATE TABLE IF NOT EXISTS stay (id INTEGER PRIMARY KEY, admission INTEGER NOT NULL REFERENCES admission, bed INTEGER NOT NULL REFERENCES bed, rate INTEGER NOT NULL, came TEXT NOT NULL, went TEXT) STRICT;
    CREATE UNIQUE INDEX IF NOT EXISTS one_patient_in_a_bed ON stay (bed) WHERE went IS NULL;
    CREATE UNIQUE INDEX IF NOT EXISTS one_bed_each ON stay (admission) WHERE went IS NULL;
    CREATE TABLE IF NOT EXISTS waiting (patient INTEGER PRIMARY KEY REFERENCES patient, kind TEXT NOT NULL, urgent INTEGER NOT NULL, since TEXT NOT NULL) STRICT;
    CREATE TABLE IF NOT EXISTS charge (id INTEGER PRIMARY KEY, admission INTEGER NOT NULL REFERENCES admission, what TEXT NOT NULL, amount INTEGER NOT NULL CHECK (amount > 0), at TEXT NOT NULL, staff TEXT NOT NULL) STRICT;
    CREATE TABLE IF NOT EXISTS payment (id INTEGER PRIMARY KEY, admission INTEGER NOT NULL REFERENCES admission, amount INTEGER NOT NULL CHECK (amount > 0), method TEXT NOT NULL, at TEXT NOT NULL, staff TEXT NOT NULL) STRICT;
    CREATE TABLE IF NOT EXISTS staff (name TEXT PRIMARY KEY, roles TEXT NOT NULL, salt BLOB NOT NULL, password BLOB NOT NULL) STRICT;
    CREATE TABLE IF NOT EXISTS event (id INTEGER PRIMARY KEY, at TEXT NOT NULL, staff TEXT NOT NULL, what TEXT NOT NULL) STRICT;
""".trimIndent()

/**
 * The hospital and its rules. Every change is one transaction, and the rule that a bed holds one patient is also an
 * index in the database, so two nurses who press the same button at the same moment can't both win.
 */
class Hospital(path: String, private val clock: Clock = Clock.systemDefaultZone()) : AutoCloseable {
    private val db: Connection = DriverManager.getConnection("jdbc:sqlite:$path")

    init {
        db.createStatement().use { statement -> SCHEMA.split(";").filter { it.isNotBlank() }.forEach { statement.execute(it) } }
    }

    override fun close() = db.close()

    fun now(): LocalDateTime = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MINUTES)

    private fun <T> list(sql: String, vararg values: Any?, read: (ResultSet) -> T): List<T> = synchronized(db) {
        db.prepareStatement(sql).use { statement ->
            values.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(read(rows)) } }
        }
    }

    private fun <T> one(sql: String, vararg values: Any?, read: (ResultSet) -> T): T? = list(sql, *values, read = read).firstOrNull()

    private fun run(sql: String, vararg values: Any?): Int = db.prepareStatement(sql).use { statement ->
        values.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
        statement.executeUpdate()
    }

    private fun insert(sql: String, vararg values: Any?): Long {
        run(sql, *values)
        return one("SELECT last_insert_rowid()") { it.getLong(1) }!!
    }

    private fun <T> change(work: () -> T): T = synchronized(db) {
        db.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        var done = false
        try {
            work().also { done = true }
        } finally {
            db.createStatement().use { it.execute(if (done) "COMMIT" else "ROLLBACK") }
        }
    }

    private fun note(by: String, what: String) = run("INSERT INTO event (at, staff, what) VALUES (?, ?, ?)", now().toString(), by, what)

    fun events(limit: Int = 100) = list("SELECT * FROM event ORDER BY id DESC LIMIT ?", limit) { Event(it.time("at"), it.getString("staff"), it.getString("what")) }

    // Wards and beds

    fun addWard(name: String, kind: Kind, rate: Money, takes: Takes, beds: Int): Long = change {
        val clean = words(name, "the ward a name", 60)
        if (rate.cents <= 0) throw Refused("A day has to cost something.")
        if (beds !in 1..200) throw Refused("A ward has from 1 to 200 beds.")
        if (one("SELECT 1 FROM ward WHERE name = ?", clean) { true } != null) throw Refused("There is a ward called $clean already.")
        val id = insert("INSERT INTO ward (name, kind, rate, takes) VALUES (?, ?, ?, ?)", clean, kind.name, rate.cents, takes.name)
        for (number in 1..beds) run("INSERT INTO bed (ward, label) VALUES (?, ?)", id, "$number")
        id
    }

    /** Patients who are in the ward already keep the price that they came for. */
    fun setRate(wardId: Long, rate: Money, by: String) = change {
        if (rate.cents <= 0) throw Refused("A day has to cost something.")
        val name = one("SELECT name FROM ward WHERE id = ?", wardId) { it.getString(1) } ?: throw Refused("There is no such ward.")
        run("UPDATE ward SET rate = ? WHERE id = ?", rate.cents, wardId)
        note(by, "A day in $name costs $rate")
    }

    private val bedQuery = """
        SELECT b.id AS bed_id, b.label, b.state, w.id AS ward_id, w.name AS ward_name, w.kind, w.rate, w.takes,
               a.id AS admission_id, p.name AS patient_name, a.came
        FROM bed b JOIN ward w ON w.id = b.ward
        LEFT JOIN stay s ON s.bed = b.id AND s.went IS NULL
        LEFT JOIN admission a ON a.id = s.admission
        LEFT JOIN patient p ON p.id = a.patient
    """

    private fun toBed(row: ResultSet): Bed {
        val ward = Ward(row.getLong("ward_id"), row.getString("ward_name"), Kind.valueOf(row.getString("kind")), Money(row.getLong("rate")), Takes.valueOf(row.getString("takes")))
        val occupant = row.getString("patient_name")?.let { Occupant(row.getLong("admission_id"), it, row.time("came")) }
        return Bed(row.getLong("bed_id"), ward, row.getString("label"), BedState.valueOf(row.getString("state")), occupant)
    }

    fun beds(): List<Bed> = list("$bedQuery ORDER BY w.id, b.id", read = ::toBed)

    fun bed(id: Long): Bed = one("$bedQuery WHERE b.id = ?", id, read = ::toBed) ?: throw Refused("There is no such bed.")

    fun setBed(id: Long, state: BedState, by: String) = change {
        val bed = bed(id)
        if (bed.patient != null) throw Refused("${bed.name} has a patient in it.")
        run("UPDATE bed SET state = ? WHERE id = ?", state.name, id)
        note(by, "${bed.name} is " + when (state) { BedState.READY -> "ready"; BedState.CLEANING -> "waiting to be cleaned"; BedState.CLOSED -> "out of use" })
    }

    // Patients

    private fun toPatient(row: ResultSet) = Patient(row.getLong("patient_id"), row.getString("name"), row.getString("sex")[0], LocalDate.parse(row.getString("born")))

    fun addPatient(name: String, sex: String, born: String, by: String): Long = change {
        val clean = words(name, "the patient a name", 100)
        if (sex != "F" && sex != "M") throw Refused("Choose F or M. Some wards are only for women or only for men.")
        val birthday = runCatching { LocalDate.parse(born) }.getOrNull()?.takeIf { it <= now().toLocalDate() && it.year > 1890 } ?: throw Refused("Give a date of birth that is in the past.")
        insert("INSERT INTO patient (name, sex, born) VALUES (?, ?, ?)", clean, sex, birthday.toString()).also { note(by, "Registered $clean") }
    }

    fun patient(id: Long) = one("SELECT id AS patient_id, * FROM patient WHERE id = ?", id, read = ::toPatient) ?: throw Refused("There is no such patient.")

    /** Finds by any part of the name, or by number. */
    fun patients(search: String): List<Patient> {
        val clean = search.trim()
        val number = clean.uppercase().removePrefix("P-").toLongOrNull() ?: -1
        return list("SELECT id AS patient_id, * FROM patient WHERE id = ? OR instr(lower(name), lower(?)) > 0 ORDER BY name LIMIT 50", number, clean, read = ::toPatient)
    }

    // Coming, moving and going

    /** Why this patient can't go into this ward, or null. */
    fun problem(patient: Patient, ward: Ward): String? {
        val child = patient.age(now().toLocalDate()) < CHILD_UNDER
        val fits = when (ward.takes) {
            Takes.ANYONE -> true
            Takes.CHILDREN -> child
            Takes.WOMEN -> !child && patient.sex == 'F'
            Takes.MEN -> !child && patient.sex == 'M'
        }
        return if (fits) null else "${ward.name} is for ${ward.takes.words}."
    }

    private fun checkFree(bed: Bed, patient: Patient) {
        if (bed.patient != null) throw Refused("${bed.name} was taken by ${bed.patient.name}.")
        if (bed.state == BedState.CLEANING) throw Refused("${bed.name} has not been cleaned yet.")
        if (bed.state == BedState.CLOSED) throw Refused("${bed.name} is out of use.")
        problem(patient, bed.ward)?.let { throw Refused(it) }
    }

    fun admit(patientId: Long, bedId: Long, by: String): Long = change {
        val (patient, bed) = patient(patientId) to bed(bedId)
        if (one("SELECT 1 FROM admission WHERE patient = ? AND went IS NULL", patientId) { true } != null) throw Refused("${patient.name} is in a bed already.")
        checkFree(bed, patient)
        val at = now().toString()
        val admission = insert("INSERT INTO admission (patient, came) VALUES (?, ?)", patientId, at)
        run("INSERT INTO stay (admission, bed, rate, came) VALUES (?, ?, ?, ?)", admission, bedId, bed.ward.rate.cents, at)
        run("DELETE FROM waiting WHERE patient = ?", patientId)
        note(by, "Admitted ${patient.name} to ${bed.name}")
        admission
    }

    fun move(admissionId: Long, bedId: Long, by: String) = change {
        val (admission, bed) = admission(admissionId) to bed(bedId)
        val old = admission.bed ?: throw Refused("${admission.patient.name} has gone home.")
        checkFree(bed, admission.patient)
        leaveBed(admissionId, old)
        run("INSERT INTO stay (admission, bed, rate, came) VALUES (?, ?, ?, ?)", admissionId, bedId, bed.ward.rate.cents, now().toString())
        note(by, "Moved ${admission.patient.name} from ${old.name} to ${bed.name}")
    }

    fun discharge(admissionId: Long, by: String) = change {
        val admission = admission(admissionId)
        val bed = admission.bed ?: throw Refused("${admission.patient.name} has gone home already.")
        leaveBed(admissionId, bed)
        run("UPDATE admission SET went = ? WHERE id = ?", now().toString(), admissionId)
        note(by, "Discharged ${admission.patient.name} from ${bed.name}")
    }

    private fun leaveBed(admission: Long, bed: Bed) {
        run("UPDATE stay SET went = ? WHERE admission = ? AND went IS NULL", now().toString(), admission)
        run("UPDATE bed SET state = 'CLEANING' WHERE id = ?", bed.id)
    }

    fun admission(id: Long): Admission {
        val row = one("SELECT a.id, a.came, a.went, p.id AS patient_id, p.name, p.sex, p.born FROM admission a JOIN patient p ON p.id = a.patient WHERE a.id = ?", id) {
            Triple(toPatient(it), it.time("came"), it.getString("went")?.let(LocalDateTime::parse))
        } ?: throw Refused("There is no such admission.")
        val stays = list("SELECT s.*, w.name AS ward_name, b.label FROM stay s JOIN bed b ON b.id = s.bed JOIN ward w ON w.id = b.ward WHERE s.admission = ? ORDER BY s.id", id) {
            Stay(it.getString("ward_name"), it.getString("label"), Money(it.getLong("rate")), it.time("came"), it.getString("went")?.let(LocalDateTime::parse))
        }
        val bed = one("SELECT bed FROM stay WHERE admission = ? AND went IS NULL", id) { it.getLong(1) }?.let(::bed)
        return Admission(id, row.first, row.second, row.third, bed, stays)
    }

    fun admissionsOf(patient: Long) = list("SELECT id FROM admission WHERE patient = ? ORDER BY id DESC", patient) { it.getLong(1) }.map(::admission)

    // The waiting list

    fun wait(patientId: Long, kind: Kind, urgent: Boolean, by: String) = change {
        val patient = patient(patientId)
        if (one("SELECT 1 FROM admission WHERE patient = ? AND went IS NULL", patientId) { true } != null) throw Refused("${patient.name} is in a bed already.")
        val since = one("SELECT since FROM waiting WHERE patient = ?", patientId) { it.getString(1) } ?: now().toString()
        run("INSERT OR REPLACE INTO waiting VALUES (?, ?, ?, ?)", patientId, kind.name, if (urgent) 1 else 0, since)
        note(by, "${patient.name} is waiting for a ${kind.name.lowercase()} bed" + if (urgent) ", urgent" else "")
    }

    fun stopWaiting(patientId: Long, by: String) = change {
        if (run("DELETE FROM waiting WHERE patient = ?", patientId) > 0) note(by, "${patient(patientId).name} is not waiting any more")
    }

    /** Urgent patients first, and then whoever has waited longest. */
    fun waiting() = list("SELECT p.id AS patient_id, p.*, w.kind, w.urgent, w.since FROM waiting w JOIN patient p ON p.id = w.patient ORDER BY w.urgent DESC, w.since, w.rowid") {
        Waiting(toPatient(it), Kind.valueOf(it.getString("kind")), it.getInt("urgent") == 1, it.time("since"))
    }

    /** Whose turn it is for this bed. */
    fun nextFor(bed: Bed) = waiting().firstOrNull { it.kind == bed.ward.kind && problem(it.patient, bed.ward) == null }

    // Money

    fun charges(admission: Long) = list("SELECT what, amount FROM charge WHERE admission = ? ORDER BY id", admission) { Charge(it.getString(1), Money(it.getLong(2))) }

    fun payments(admission: Long) = list("SELECT * FROM payment WHERE admission = ? ORDER BY id", admission) { Payment(Money(it.getLong("amount")), it.getString("method"), it.time("at"), it.getString("staff")) }

    fun bill(admission: Admission): Bill =
        Billing.bill(admission.stays, charges(admission.id), payments(admission.id).fold(Money(0)) { sum, p -> sum + p.amount }, admission.until ?: now())

    fun addCharge(admissionId: Long, what: String, amount: Money, by: String) = change {
        val patient = admission(admissionId).patient
        val clean = words(what, "the charge a name", 60)
        if (amount.cents <= 0) throw Refused("The amount has to be more than nothing.")
        insert("INSERT INTO charge (admission, what, amount, at, staff) VALUES (?, ?, ?, ?, ?)", admissionId, clean, amount.cents, now().toString(), by)
        note(by, "Charged ${patient.name} $amount for $clean")
    }

    /** Takes no more than what is owed once the patient has gone home. Before that, someone may pay ahead. */
    fun pay(admissionId: Long, amount: Money, method: String, by: String) = change {
        val admission = admission(admissionId)
        if (amount.cents <= 0) throw Refused("The amount has to be more than nothing.")
        val due = bill(admission).due
        if (admission.until != null && amount > due) throw Refused("Only ${maxOf(due, Money(0))} is left to pay.")
        insert("INSERT INTO payment (admission, amount, method, at, staff) VALUES (?, ?, ?, ?, ?)", admissionId, amount.cents, words(method, "the way it was paid", 30), now().toString(), by)
        note(by, "${admission.patient.name} paid $amount")
    }

    /** Everyone who has gone home and still owes something. */
    fun owing() = list("SELECT id FROM admission WHERE went IS NOT NULL ORDER BY went") { it.getLong(1) }.map(::admission).map { it to bill(it).due }.filter { it.second.cents > 0 }

    // Staff

    fun addStaff(name: String, roles: Set<Role>, password: String) = change {
        val clean = words(name, "a name", 60)
        if (password.length < 10) throw Refused("Choose a password of 10 characters or more.")
        if (roles.isEmpty()) throw Refused("Give at least one role: ward or billing.")
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        if (one("SELECT 1 FROM staff WHERE name = ?", clean) { true } != null) throw Refused("$clean is here already.")
        run("INSERT INTO staff VALUES (?, ?, ?, ?)", clean, roles.joinToString(" "), salt, hash(password, salt))
    }

    fun signIn(name: String, password: String): Staff? {
        val row = one("SELECT * FROM staff WHERE name = ?", name.trim()) { Triple(it.getString("roles"), it.getBytes("salt"), it.getBytes("password")) }
        val given = hash(password, row?.second ?: ByteArray(16)) // as much work for a name that isn't here
        return if (row != null && MessageDigest.isEqual(given, row.third)) Staff(name.trim(), row.first.split(" ").map(Role::valueOf).toSet()) else null
    }

    private fun hash(password: String, salt: ByteArray) = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(password.toCharArray(), salt, 210_000, 256)).encoded

    private fun words(value: String, what: String, longest: Int): String {
        val clean = value.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) throw Refused("Give $what.")
        if (clean.length > longest) throw Refused("Keep it to $longest characters.")
        return clean
    }
}

private fun ResultSet.time(column: String): LocalDateTime = LocalDateTime.parse(getString(column))
