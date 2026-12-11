package app.mantrailing.feedback

import app.mantrailing.sync.CloudApi
import app.mantrailing.sync.CloudException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Signaler un problème : envoi à l'API (sans compte), contre un faux serveur. */
class FeedbackApiTest {
    private val server = MockWebServer()
    private val app = AppInfo("0.1.0 (70)", "15 (API 35)", "Google Pixel 8")

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.close()

    @Test
    fun `signalement envoye sans jeton, ticket rendu`() = runTest {
        server.enqueue(MockResponse.Builder().code(201).body("""{"number":12,"url":"https://github.com/x/y/issues/12"}""").build())

        val sent = FeedbackApi(CloudApi(server.url("/").toString())).send(FeedbackCategory.SUGGESTION, "  Mode nuit ", " Plus sombre \n", app, null)

        assertEquals(FeedbackOutcome.Sent(12, "https://github.com/x/y/issues/12"), sent)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/feedback", req.url.encodedPath)
        assertNull(req.headers["Authorization"])
        val body = Json.parseToJsonElement(req.body!!.utf8()).jsonObject
        assertEquals("suggestion", body["category"]!!.jsonPrimitive.content)
        assertEquals("Mode nuit", body["title"]!!.jsonPrimitive.content)
        assertEquals("Plus sombre", body["description"]!!.jsonPrimitive.content)
        assertEquals("Google Pixel 8", body["app"]!!.jsonObject["device"]!!.jsonPrimitive.content)
    }

    @Test
    fun `refus du serveur - message rendu tel quel`() = runTest {
        server.enqueue(MockResponse.Builder().code(502).body("""{"error":"Envoi du signalement impossible pour le moment, réessaie plus tard."}""").build())
        try {
            FeedbackApi(CloudApi(server.url("/").toString())).send(FeedbackCategory.BUG, "Carte grise", "Rien ne s'affiche", app, "AAAA")
            fail("erreur attendue")
        } catch (e: CloudException) {
            assertEquals(502, e.status)
            assertEquals("Envoi du signalement impossible pour le moment, réessaie plus tard.", e.message)
        }
        assertTrue(server.takeRequest().body!!.utf8().contains(""""screenshot":"AAAA""""))
    }

    @Test
    fun `envoi possible avec un titre de 3 caracteres et une description`() {
        assertFalse(Feedback.canSend("ab", "texte"))
        assertFalse(Feedback.canSend("  abc  ".replace("c", " "), "texte"))
        assertFalse(Feedback.canSend("Bug", "   "))
        assertTrue(Feedback.canSend("Bug", "texte"))
    }
}
