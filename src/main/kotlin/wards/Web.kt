package wards

import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.html.respondHtml
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.html.HTML

private const val COOKIE = "session"
private const val SHIFT = 12 * 3600_000L
private const val QUARTER = 15 * 60_000L
private const val MOST_TRIES = 5

/** One person who is signed in, on one computer. [message] is shown once, on the next page. */
class Session(val staff: Staff, val expires: Long) {
    var message: String? = null
    var wrong = false
}

/** Sign-ins are kept in memory, so everyone signs in again after a restart. */
class Sessions(private val time: () -> Long) {
    private val open = ConcurrentHashMap<String, Session>()
    private val tries = ConcurrentHashMap<String, List<Long>>()

    fun start(staff: Staff): String {
        open.values.removeIf { it.expires < time() }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        open[token] = Session(staff, time() + SHIFT)
        return token
    }

    fun find(token: String?): Session? = token?.let(open::get)?.takeIf { it.expires > time() }

    fun end(token: String?) {
        if (token != null) open.remove(token)
    }

    fun mayTry(name: String) = recent(name).size < MOST_TRIES

    fun failed(name: String) {
        if (tries.size > 10_000) tries.clear()
        tries[name] = recent(name) + time()
    }

    private fun recent(name: String) = tries[name].orEmpty().filter { it > time() - QUARTER }
}

fun Application.wards(hospital: Hospital, secure: Boolean = false, time: () -> Long = System::currentTimeMillis) {
    val sessions = Sessions(time)

    intercept(ApplicationCallPipeline.Plugins) {
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Cache-Control", "no-store")
        call.response.header("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'")
        val path = call.request.path()
        // A form on another website sends its own address along, and is turned away.
        val origin = call.request.header(HttpHeaders.Origin)
        if (call.request.httpMethod == HttpMethod.Post && origin != null && origin.substringAfter("://") != call.request.header(HttpHeaders.Host)) {
            call.respondText("This form did not come from here.", status = HttpStatusCode.Forbidden)
            return@intercept finish()
        }
        if (path != "/style.css" && path != "/sign-in" && call.session(sessions) == null) {
            call.respondRedirect("/sign-in")
            return@intercept finish()
        }
    }

    routing {
        get("/style.css") {
            call.respondText(Application::class.java.getResource("/style.css")!!.readText(), ContentType.Text.CSS)
        }
        signingIn(hospital, sessions, secure)
        looking(hospital, sessions)
        working(hospital, sessions)
    }
}

private fun ApplicationCall.session(sessions: Sessions) = sessions.find(request.cookies[COOKIE])

private suspend fun ApplicationCall.show(sessions: Sessions, page: HTML.(Session) -> Unit) {
    val session = session(sessions)!!
    respondHtml { page(session) }
    session.message = null
}

private fun Route.signingIn(hospital: Hospital, sessions: Sessions, secure: Boolean) {
    get("/sign-in") { call.respondHtml { signInPage(null) } }
    post("/sign-in") {
        val form = call.receiveParameters()
        val name = form["name"].orEmpty().trim()
        if (!sessions.mayTry(name)) {
            return@post call.respondHtml(HttpStatusCode.TooManyRequests) { signInPage("Too many tries. Wait a quarter of an hour.") }
        }
        val staff = hospital.signIn(name, form["password"].orEmpty())
        if (staff == null) {
            sessions.failed(name)
            return@post call.respondHtml(HttpStatusCode.Unauthorized) { signInPage("That name and password don't go together.") }
        }
        call.response.cookies.append(Cookie(COOKIE, sessions.start(staff), httpOnly = true, secure = secure, path = "/", extensions = mapOf("SameSite" to "Strict")))
        call.respondRedirect("/")
    }
    post("/sign-out") {
        sessions.end(call.request.cookies[COOKIE])
        call.respondRedirect("/sign-in")
    }
}

private fun Route.looking(hospital: Hospital, sessions: Sessions) {
    suspend fun ApplicationCall.showOr404(page: HTML.(Session) -> Unit) {
        try {
            show(sessions, page)
        } catch (e: Refused) {
            respondText(e.message!!, status = HttpStatusCode.NotFound)
        }
    }
    get("/") { call.show(sessions) { boardPage(it, hospital) } }
    get("/patients") {
        val search = call.request.queryParameters["search"].orEmpty()
        call.show(sessions) { patientsPage(it, search, hospital.patients(search)) }
    }
    get("/patients/{id}") { call.showOr404 { patientPage(it, hospital, hospital.patient(call.id())) } }
    get("/beds/{id}") { call.showOr404 { bedPage(it, hospital, hospital.bed(call.id())) } }
    get("/admissions/{id}") { call.showOr404 { admissionPage(it, hospital, hospital.admission(call.id())) } }
    get("/admissions/{id}/bill.txt") {
        try {
            val admission = hospital.admission(call.id())
            val patient = admission.patient
            call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "bill-${patient.number}-${admission.id}.txt").toString())
            call.respondText(Billing.text(patient.name, patient.number, admission.from, admission.until, hospital.bill(admission)))
        } catch (e: Refused) {
            call.respondText(e.message!!, status = HttpStatusCode.NotFound)
        }
    }
    get("/owing") { call.show(sessions) { owingPage(it, hospital.owing()) } }
    get("/log") { call.show(sessions) { logPage(it, hospital.events()) } }
}

private fun ApplicationCall.id(name: String = "id") = parameters[name]?.toLongOrNull() ?: throw Refused("There is nothing here.")

private fun Parameters.id(name: String) = get(name)?.toLongOrNull() ?: throw Refused("Choose one from the list.")

private fun Route.working(hospital: Hospital, sessions: Sessions) {
    /** Does something for someone who may do it, and then shows a page with what came of it. */
    fun action(path: String, role: Role, back: (ApplicationCall) -> String, work: (ApplicationCall, Parameters, String) -> Pair<String, String>) = post(path) {
        val form = call.receiveParameters()
        val session = call.session(sessions)!!
        val next = try {
            if (role !in session.staff.roles) throw Refused("That takes the role \"${role.name.lowercase()}\", which you don't have.")
            val (page, message) = work(call, form, session.staff.name)
            session.message = message
            session.wrong = false
            page
        } catch (e: Refused) {
            session.message = e.message
            session.wrong = true
            back(call)
        }
        call.respondRedirect(next)
    }
    val board = { _: ApplicationCall -> "/" }
    val admission = { call: ApplicationCall -> "/admissions/${call.parameters["id"]}" }
    val patient = { call: ApplicationCall -> "/patients/${call.parameters["id"]}" }
    val bed = { call: ApplicationCall -> "/beds/${call.parameters["id"]}" }

    action("/patients", Role.WARD, { "/patients" }) { _, form, by ->
        "/patients/${hospital.addPatient(form["name"].orEmpty(), form["sex"].orEmpty(), form["born"].orEmpty(), by)}" to "Registered."
    }
    action("/patients/{id}/wait", Role.WARD, patient) { call, form, by ->
        hospital.wait(call.id(), if (form["kind"] == "PRIVATE") Kind.PRIVATE else Kind.GENERAL, form["urgent"] == "yes", by)
        "/" to "Added to the waiting list."
    }
    action("/patients/{id}/stop-waiting", Role.WARD, patient) { call, _, by ->
        hospital.stopWaiting(call.id(), by)
        "/" to "Taken off the waiting list."
    }
    action("/patients/{id}/admit", Role.WARD, patient) { call, form, by ->
        "/admissions/${hospital.admit(call.id(), form.id("bed"), by)}" to "Admitted."
    }
    action("/beds/{id}/state", Role.WARD, bed) { call, form, by ->
        val state = BedState.entries.firstOrNull { it.name == form["state"] } ?: throw Refused("Choose one from the list.")
        hospital.setBed(call.id(), state, by)
        "/" to "Changed."
    }
    action("/admissions/{id}/move", Role.WARD, admission) { call, form, by ->
        hospital.move(call.id(), form.id("bed"), by)
        admission(call) to "Moved."
    }
    action("/admissions/{id}/discharge", Role.WARD, admission) { call, _, by ->
        hospital.discharge(call.id(), by)
        admission(call) to "Discharged. The bed is waiting to be cleaned."
    }
    action("/admissions/{id}/charge", Role.BILLING, admission) { call, form, by ->
        hospital.addCharge(call.id(), form["what"].orEmpty(), Money.parse(form["amount"].orEmpty()), by)
        admission(call) to "Added to the bill."
    }
    action("/admissions/{id}/pay", Role.BILLING, admission) { call, form, by ->
        hospital.pay(call.id(), Money.parse(form["amount"].orEmpty()), form["method"].orEmpty(), by)
        admission(call) to "Payment saved."
    }
    action("/wards", Role.BILLING, board) { _, form, _ ->
        val kind = if (form["kind"] == "PRIVATE") Kind.PRIVATE else Kind.GENERAL
        val takes = Takes.entries.firstOrNull { it.name == form["takes"] } ?: Takes.ANYONE
        hospital.addWard(form["name"].orEmpty(), kind, Money.parse(form["rate"].orEmpty()), takes, form["beds"]?.toIntOrNull() ?: 0)
        "/" to "Ward added."
    }
    action("/prices", Role.BILLING, board) { _, form, by ->
        hospital.setRate(form.id("ward"), Money.parse(form["rate"].orEmpty()), by)
        "/" to "Changed, for everyone who comes from now on."
    }
}
