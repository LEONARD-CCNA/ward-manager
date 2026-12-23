package wards

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class WebTest {
    private var now = 0L

    private fun with(work: suspend ApplicationTestBuilder.(HttpClient) -> Unit) = testApplication {
        demo().use { hospital ->
            application { wards(hospital, time = { now }) }
            work(createClient { followRedirects = false })
        }
    }

    private suspend fun HttpClient.send(path: String, cookie: String?, vararg fields: Pair<String, String>, origin: String? = null): HttpResponse =
        submitForm(path, parameters { fields.forEach { append(it.first, it.second) } }) {
            cookie?.let { header(HttpHeaders.Cookie, it) }
            origin?.let { header(HttpHeaders.Origin, it) }
            header(HttpHeaders.Host, "wards.example")
        }

    private suspend fun HttpClient.page(path: String, cookie: String) = get(path) { header(HttpHeaders.Cookie, cookie) }

    private suspend fun HttpClient.signIn(name: String): String {
        val answer = send("/sign-in", null, "name" to name, "password" to "demo-password")
        val cookie = answer.headers[HttpHeaders.SetCookie]!!
        assertContains(cookie, "HttpOnly")
        assertContains(cookie, "SameSite=Strict")
        return cookie.substringBefore(';')
    }

    @Test
    fun `everything needs a sign-in`() = with { client ->
        for (path in listOf("/", "/patients", "/admissions/1", "/admissions/1/bill.txt", "/log")) {
            val answer = client.get(path)
            assertEquals(HttpStatusCode.Found to "/sign-in", answer.status to answer.headers[HttpHeaders.Location], path)
        }
        assertEquals("/sign-in", client.send("/admissions/1/discharge", null).headers[HttpHeaders.Location])
    }

    @Test
    fun `admitting the next patient on the list`() = with { client ->
        val cookie = client.signIn("Wanjiku")
        val board = client.page("/", cookie).bodyAsText()
        assertContains(board, "Halima Yusuf")
        assertContains(board, "day 14")
        val bed = client.page("/beds/9", cookie).bodyAsText()
        assertContains(bed, "Admit Joseph Mwangi")
        val patient = Regex("/patients/(\\d+)/admit").find(bed)!!.groupValues[1]
        val answer = client.send("/patients/$patient/admit", cookie, "bed" to "9")
        val page = client.page(answer.headers[HttpHeaders.Location]!!, cookie).bodyAsText()
        assertContains(page, "Admitted.")
        assertContains(page, "Joseph Mwangi")
        assertFalse(client.page("/", cookie).bodyAsText().contains("Admitted."), "a message is shown once")
    }

    @Test
    fun `people can only do what belongs to their job`() = with { client ->
        val kevin = client.signIn("Kevin")
        val answer = client.send("/admissions/1/discharge", kevin)
        assertContains(client.page(answer.headers[HttpHeaders.Location]!!, kevin).bodyAsText(), "That takes the role &quot;ward&quot;")
        client.send("/admissions/1/charge", kevin, "what" to "Blood <b>test</b>", "amount" to "800")
        val page = client.page("/admissions/1", kevin).bodyAsText()
        assertContains(page, "Blood &lt;b&gt;test&lt;/b&gt;")
        assertContains(client.page("/admissions/1/bill.txt", kevin).bodyAsText(), "KSh 800")
    }

    @Test
    fun `forms from elsewhere are turned away`() = with { client ->
        val cookie = client.signIn("Wanjiku")
        assertEquals(HttpStatusCode.Forbidden, client.send("/admissions/1/discharge", cookie, origin = "https://evil.example").status)
        assertEquals(HttpStatusCode.Found, client.send("/admissions/1/discharge", cookie, origin = "https://wards.example").status)
    }

    @Test
    fun `guessing is stopped, and a shift ends`() = with { client ->
        val cookie = client.signIn("Wanjiku")
        repeat(5) { assertEquals(HttpStatusCode.Unauthorized, client.send("/sign-in", null, "name" to "Kevin", "password" to "guess").status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.send("/sign-in", null, "name" to "Kevin", "password" to "demo-password").status)
        now += 16 * 60_000
        client.signIn("Kevin")
        now += 12 * 3600_000
        assertEquals("/sign-in", client.page("/", cookie).headers[HttpHeaders.Location])
    }

    @Test
    fun `addresses that lead nowhere`() = with { client ->
        val cookie = client.signIn("Wanjiku")
        for (path in listOf("/patients/999", "/beds/abc", "/admissions/0", "/admissions/0/bill.txt", "/nothing")) {
            assertEquals(HttpStatusCode.NotFound, client.page(path, cookie).status, path)
        }
        client.send("/patients/2/admit", cookie, "bed" to "x")
        assertContains(client.page("/", cookie).bodyAsText(), "Choose one from the list.")
    }
}
