package io.github.kdroidfilter.seforimapp.features.sourceassistant

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssistantModelTest {
    private val base = SourceCard(1, 10, "אבות", "בן שלש עשרה למצוות", foundation = true)
    private val commentary = SourceCard(2, 20, "פירוש על אבות", "בהגיע הנער לגיל בר מצווה")

    @Test
    fun linksRunInBothDirections() {
        assertEquals(SourceAction.BASE, followLink("מה המקור", listOf(commentary))?.action)
        assertEquals(SourceAction.COMMENTARIES, followLink("מה הטעם", listOf(base))?.action)
        assertNull(followLink("מה המקור", listOf(base)))
    }

    @Test
    fun weakPlannerRecoversAndInspectsParentBeforeWriting() =
        runBlocking {
            val steps = mutableListOf<SourceStep>()
            val calls = mutableListOf<ResearchCall>()
            val model =
                AssistantModel { _, data, _ ->
                    when {
                        "passages" in data ->
                            parseDecision("""{"sources":[null,{"id":1,"quote":"בן שלש עשרה למצוות"},{"id":2,"quote":"טקסט בדוי"}]}""")
                        "sources" in data ->
                            parseDecision("""{"paragraphs":[{"id":1,"text":"בן שלש עשרה למצוות."}]}""")
                        else -> buildJsonObject {}
                    }
                }
            val research = SourceResearch(model, { steps.add(it) }, AssistantOptions(full = true, limit = 1))
            val answer =
                research.run("מה המקור למצוות", emptyList(), null, emptyList(), null) {
                    calls.add(it)
                    SourceAnswer(listOf(if (it.action == SourceAction.BASE) base else commentary))
                }
            assertEquals(listOf(SourceAction.SEARCH, SourceAction.BASE), calls.map { it.action })
            assertEquals(commentary, calls.last().target)
            assertEquals(base.lineId, answer.cards.single().lineId)
            assertEquals(1, answer.paragraphs.single().id)
            val review = steps.last { it.action == SourceAction.REVIEW }
            assertEquals(2, review.results.size)
            assertEquals(listOf(base.lineId), review.selected)
            assertEquals(answer.paragraphs.single().text, steps.last().output)
            assertTrue(answer.markdown("שאלה", "סיכום").contains("[אבות](${base.link})"))
        }

    @Test
    fun paragraphMustMatchItsOwnSource() {
        val draft =
            parseDecision(
                """{"paragraphs":[{"id":2,"text":"בן שלש עשרה למצוות"},{"id":7,"text":"בן שלש עשרה למצוות"}]}""",
            )
        val cards = listOf(base, commentary).map { it.copy(evidence = it.excerpt) }
        assertTrue(citedAnswer(cards, draft).paragraphs.isEmpty())
        assertTrue(literalMatches("שלש עשרה", cards).single().summary == null)
        assertTrue(literalMatches("שלש שנים", cards).isEmpty())
    }

    @Test
    fun endpointsRejectPlaintextAndCredentials() {
        assertNull(completionUri("http://example.org/v1"))
        assertNull(completionUri("https://a:b@example.org/v1"))
        assertNull(completionUri("https://example.org/v1?token=a"))
        assertEquals("/v1/chat/completions", completionUri("https://example.org/v1/chat/completions/")?.path)
    }

    @Test
    fun compatibleApiFallsBackWithoutSendingSecretInBody() =
        runBlocking {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val requests = mutableListOf<Pair<String?, String>>()
            server.createContext("/v1/chat/completions") { exchange ->
                val body = exchange.requestBody.bufferedReader().readText()
                requests.add(exchange.requestHeaders.getFirst("Authorization") to body)
                val output = """{"choices":[{"message":{"content":"{\"status\":\"ok\"}"}}]}""".toByteArray()
                exchange.sendResponseHeaders(if (requests.size == 1) 400 else 200, output.size.toLong())
                exchange.responseBody.use { it.write(output) }
            }
            server.start()
            try {
                val options = AssistantOptions(api = true, endpoint = "http://127.0.0.1:${server.address.port}/v1", model = "tiny")
                assertTrue(ApiModel(options, "fake-test-key").checkConnection())
                assertEquals(2, requests.size)
                assertTrue(requests.all { it.first == "Bearer fake-test-key" && "fake-test-key" !in it.second })
                assertTrue("response_format" in Json.parseToJsonElement(requests.first().second).jsonObject)
                assertFalse("response_format" in Json.parseToJsonElement(requests.last().second).jsonObject)
            } finally {
                server.stop(0)
            }
        }
}
