package wards

import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.html.DIV
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.dd
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.dl
import kotlinx.html.dt
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.lang
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.nav
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.title
import kotlinx.html.tr
import kotlinx.html.ul

private val MOMENT = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH)

private fun HTML.shell(name: String, session: Session?, refresh: Boolean = false, content: DIV.() -> Unit) {
    lang = "en"
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1")
        if (refresh) {
            meta(content = "60") { httpEquiv = "refresh" }
        }
        title("$name - ward-manager")
        link(rel = "stylesheet", href = "/style.css")
    }
    body {
        if (session != null) {
            header {
                nav {
                    a("/") { +"Beds" }
                    a("/patients") { +"Patients" }
                    a("/owing") { +"To pay" }
                    a("/log") { +"Log" }
                }
                form("/sign-out", method = FormMethod.post) {
                    span { +session.staff.name }
                    button(classes = "plain") { +"Sign out" }
                }
            }
        }
        main {
            div(if (session == null) "narrow" else null) {
                h1 { +name }
                session?.message?.let {
                    p(if (session.wrong) "note bad" else "note") {
                        attributes["role"] = if (session.wrong) "alert" else "status"
                        +it
                    }
                }
                content()
            }
        }
    }
}

private fun FlowContent.post(path: String, kind: String = "row", content: kotlinx.html.FORM.() -> Unit) = form(path, method = FormMethod.post, classes = kind) { content() }

private fun FlowContent.field(name: String, words: String, type: InputType = InputType.text, more: kotlinx.html.INPUT.() -> Unit = {}) = label {
    +words
    input(type, name = name) {
        required = true
        more()
    }
}

private fun FlowContent.choice(name: String, words: String, options: List<Pair<String, String>>) = label {
    +words
    select {
        this.name = name
        options.forEach { (value, text) -> option { this.value = value; +text } }
    }
}

fun HTML.signInPage(problem: String?) = shell("ward-manager", null) {
    if (problem != null) p("note bad") { attributes["role"] = "alert"; +problem }
    post("/sign-in", "stack") {
        field("name", "Name") { attributes["autocomplete"] = "username"; autoFocus = true }
        field("password", "Password", InputType.password) { attributes["autocomplete"] = "current-password" }
        button { +"Sign in" }
    }
}

fun HTML.boardPage(session: Session, hospital: Hospital) = shell("Beds", session, refresh = true) {
    val beds = hospital.beds()
    val waiting = hospital.waiting()
    val now = hospital.now()
    p("figures") {
        span { strong { +"${beds.count { it.free }}" }; +" free" }
        span { strong { +"${beds.count { it.patient != null }}" }; +" taken" }
        span { strong { +"${beds.count { it.patient == null && it.state == BedState.CLEANING }}" }; +" to clean" }
        span { strong { +"${waiting.size}" }; +" waiting" }
    }
    if (waiting.isNotEmpty()) {
        section {
            h2 { +"Waiting for a bed" }
            ul("list") {
                for (w in waiting) {
                    li {
                        a("/patients/${w.patient.id}") { +w.patient.name }
                        span { +"${w.kind.name.lowercase()}, since ${w.since.format(MOMENT)}" }
                        if (w.urgent) span("badge red") { +"urgent" }
                        beds.firstOrNull { it.free && hospital.nextFor(it) == w }?.let { bed -> a("/beds/${bed.id}", classes = "badge") { +"${bed.name} is free" } }
                    }
                }
            }
        }
    }
    for ((ward, inWard) in beds.groupBy { it.ward }) {
        section {
            h2 {
                +ward.name
                span { +" ${ward.kind.name.lowercase()}, ${ward.takes.words}, ${ward.rate} a day. ${inWard.count { it.patient != null }} of ${inWard.size} taken" }
            }
            div("beds") {
                for (bed in inWard) {
                    val patient = bed.patient
                    val (kind, words) = when {
                        patient != null -> "taken" to patient.name
                        bed.state == BedState.CLEANING -> "cleaning" to "To clean"
                        bed.state == BedState.CLOSED -> "closed" to "Out of use"
                        else -> "free" to "Free"
                    }
                    a(if (patient != null) "/admissions/${patient.admission}" else "/beds/${bed.id}", classes = "bed $kind") {
                        span { +"Bed ${bed.label}" }
                        strong { +words }
                        if (patient != null) span { +"day ${ChronoUnit.DAYS.between(patient.since.toLocalDate(), now.toLocalDate()) + 1}" }
                    }
                }
            }
        }
    }
    if (beds.isEmpty()) p { +"There are no wards yet." }
    if (Role.BILLING in session.staff.roles) {
        details {
            summary { +"Add a ward" }
            post("/wards") {
                field("name", "Name")
                choice("kind", "Kind", listOf("GENERAL" to "general", "PRIVATE" to "private"))
                choice("takes", "For", Takes.entries.map { it.name to it.words })
                field("rate", "Price of a day, KSh") { attributes["inputmode"] = "decimal" }
                field("beds", "Beds", InputType.number) { min = "1"; max = "200" }
                button { +"Add ward" }
            }
        }
        if (beds.isNotEmpty()) {
            details {
                summary { +"Change a price" }
                post("/prices") {
                    choice("ward", "Ward", beds.map { it.ward }.distinct().map { "${it.id}" to "${it.name}, ${it.rate} now" })
                    field("rate", "Price of a day, KSh") { attributes["inputmode"] = "decimal" }
                    button(classes = "second") { +"Change" }
                }
            }
        }
    }
}

fun HTML.patientsPage(session: Session, search: String, found: List<Patient>) = shell("Patients", session) {
    form("/patients", classes = "row") {
        label { +"Name or number"; input(InputType.search, name = "search") { value = search } }
        button { +"Search" }
    }
    if (found.isEmpty()) p { +(if (search.isBlank()) "Nobody is registered yet." else "Nobody fits \"$search\".") }
    ul("list") {
        for (patient in found) {
            li {
                a("/patients/${patient.id}") { +patient.name }
                span { +"${patient.number}, born ${date(patient.born.atStartOfDay())}" }
            }
        }
    }
    if (Role.WARD in session.staff.roles) {
        h2 { +"Register a patient" }
        post("/patients") {
            field("name", "Name") { maxLength = "100" }
            choice("sex", "Sex", listOf("F" to "F", "M" to "M"))
            field("born", "Date of birth", InputType.date)
            button { +"Register" }
        }
    }
}

fun HTML.patientPage(session: Session, hospital: Hospital, patient: Patient) = shell(patient.name, session) {
    p { +"${patient.number}, ${patient.sex}, born ${date(patient.born.atStartOfDay())}, ${patient.age(hospital.now().toLocalDate())} years old" }
    val admissions = hospital.admissionsOf(patient.id)
    val waiting = hospital.waiting().firstOrNull { it.patient.id == patient.id }
    if (admissions.none { it.until == null } && Role.WARD in session.staff.roles) {
        val free = hospital.beds().filter { it.free && hospital.problem(patient, it.ward) == null }
        h2 { +"Admit" }
        if (free.isEmpty()) {
            p { +"No bed is free that ${patient.name} can go to." }
        } else {
            post("/patients/${patient.id}/admit") {
                choice("bed", "Bed", free.sortedByDescending { it.ward.kind == waiting?.kind }.map { "${it.id}" to "${it.name}, ${it.ward.rate} a day" })
                button { +"Admit" }
            }
        }
        h2 { +"Waiting list" }
        if (waiting != null) {
            p { +"Waiting for a ${waiting.kind.name.lowercase()} bed since ${waiting.since.format(MOMENT)}${if (waiting.urgent) ", urgent" else ""}." }
            post("/patients/${patient.id}/stop-waiting") { button(classes = "second") { +"Take off the list" } }
        } else {
            post("/patients/${patient.id}/wait") {
                choice("kind", "Kind of bed", listOf("GENERAL" to "general", "PRIVATE" to "private"))
                label("tick") { input(InputType.checkBox, name = "urgent") { value = "yes" }; +"Urgent" }
                button(classes = "second") { +"Add to the list" }
            }
        }
    }
    if (admissions.isNotEmpty()) {
        h2 { +"Admissions" }
        ul("list") {
            for (admission in admissions) {
                li {
                    a("/admissions/${admission.id}") { +"${date(admission.from)} to ${admission.until?.let(::date) ?: "now"}" }
                    span { +admission.stays.joinToString(", then ") { it.ward } }
                }
            }
        }
    }
}

fun HTML.bedPage(session: Session, hospital: Hospital, bed: Bed) = shell(bed.name, session) {
    val patient = bed.patient
    if (patient != null) {
        p { a("/admissions/${patient.admission}") { +patient.name }; +" is in this bed." }
        return@shell
    }
    p { +when (bed.state) { BedState.READY -> "Free."; BedState.CLEANING -> "It has to be cleaned before someone else can have it."; BedState.CLOSED -> "Out of use." } }
    if (Role.WARD !in session.staff.roles) return@shell
    if (bed.free) {
        val next = hospital.nextFor(bed)
        if (next != null) {
            h2 { +"Next on the waiting list" }
            post("/patients/${next.patient.id}/admit") {
                input(InputType.hidden, name = "bed") { value = "${bed.id}" }
                p { +"${next.patient.name}, waiting since ${next.since.format(MOMENT)}${if (next.urgent) ", urgent" else ""}" }
                button { +"Admit ${next.patient.name}" }
            }
        } else {
            p { +"Nobody on the waiting list is waiting for this bed. To put someone else in it, open "; a("/patients") { +"the patient" }; +"." }
        }
    }
    post("/beds/${bed.id}/state") {
        if (bed.state != BedState.READY) button { name = "state"; value = "READY"; +(if (bed.state == BedState.CLEANING) "It is clean" else "Use it again") }
        if (bed.state != BedState.CLOSED) button(classes = "second") { name = "state"; value = "CLOSED"; +"Take it out of use" }
    }
}

fun HTML.admissionPage(session: Session, hospital: Hospital, admission: Admission) = shell(admission.patient.name, session) {
    val bill = hospital.bill(admission)
    val billing = Role.BILLING in session.staff.roles
    p {
        a("/patients/${admission.patient.id}") { +admission.patient.number }
        +", came on ${admission.from.format(MOMENT)}. "
        +(admission.until?.let { "Went home on ${it.format(MOMENT)}." } ?: "In ${admission.bed!!.name}.")
    }
    if (admission.until == null && Role.WARD in session.staff.roles) {
        val free = hospital.beds().filter { it.free && hospital.problem(admission.patient, it.ward) == null }
        if (free.isNotEmpty()) {
            post("/admissions/${admission.id}/move") {
                choice("bed", "Move to", free.map { "${it.id}" to "${it.name}, ${it.ward.rate} a day" })
                button(classes = "second") { +"Move" }
            }
        }
        details {
            summary { +"Discharge" }
            post("/admissions/${admission.id}/discharge") { button { +"Discharge ${admission.patient.name} now" } }
        }
    }
    h2 { +(if (admission.until == null) "Bill so far" else "Bill") }
    div("scroll") {
        table {
            tbody {
                fun row(what: String, amount: Money, kind: String? = null) = tr(kind) { th { +what }; td { +"$amount" } }
                bill.lines.forEach { row("${it.what}, ${days(it.days)} at ${it.rate}", it.amount) }
                if (bill.discount.cents > 0) row("${bill.discountPercent}% off for more than ${bill.discountAfter} days", Money(0) - bill.discount)
                bill.charges.forEach { row(it.what, it.amount) }
                row("Total", bill.total, "sum")
                hospital.payments(admission.id).forEach { row("Paid by ${it.method}, ${it.at.format(MOMENT)}", Money(0) - it.amount) }
                row(if (bill.due.cents < 0) "To give back" else "To pay", if (bill.due.cents < 0) Money(0) - bill.due else bill.due, "sum")
            }
        }
    }
    p { a("/admissions/${admission.id}/bill.txt") { +"Bill as a text file" } }
    if (billing) {
        div("columns") {
            section {
                h2 { +"Add a charge" }
                post("/admissions/${admission.id}/charge") {
                    field("what", "For") { maxLength = "60" }
                    field("amount", "Amount, KSh") { attributes["inputmode"] = "decimal" }
                    button(classes = "second") { +"Add" }
                }
            }
            section {
                h2 { +"Take a payment" }
                post("/admissions/${admission.id}/pay") {
                    field("amount", "Amount, KSh") { attributes["inputmode"] = "decimal" }
                    choice("method", "Paid by", listOf("cash", "M-Pesa", "card", "insurance").map { it to it })
                    button { +"Save payment" }
                }
            }
        }
    }
    h2 { +"Beds" }
    ul("list") {
        for (stay in admission.stays) li { span { +"${stay.ward}, bed ${stay.bed}" }; span { +"${stay.from.format(MOMENT)} to ${stay.until?.format(MOMENT) ?: "now"}" } }
    }
}

fun HTML.owingPage(session: Session, owing: List<Pair<Admission, Money>>) = shell("To pay", session) {
    if (owing.isEmpty()) p { +"Everyone who has gone home has paid." }
    dl("owing") {
        for ((admission, due) in owing) {
            dt { a("/admissions/${admission.id}") { +admission.patient.name }; +", went home on ${date(admission.until!!)}" }
            dd { +"$due" }
        }
    }
}

fun HTML.logPage(session: Session, events: List<Event>) = shell("Log", session) {
    ul("list") {
        for (event in events) li { span { +event.what }; span { +"${event.by}, ${event.at.format(MOMENT)}" } }
    }
}
