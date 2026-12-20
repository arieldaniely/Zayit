package io.github.kdroidfilter.seforimapp.features.sourceassistant

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResearchAgentsTest {
    private val quote = "בן שלש עשרה למצוות"
    private val source = SourceCard(1, 1, "משנה אבות", "$quote. טקסט נוסף", foundation = true)
    private val question = "מהו גיל המצוות?"

    @Test
    fun eachAgentReceivesOnlyItsOwnInputs() =
        runBlocking {
            val messages = mutableListOf<JsonObject>()
            val prompts = mutableSetOf<String>()
            val steps = mutableListOf<SourceStep>()
            val model =
                AssistantModel { prompt, input, _ ->
                    prompts.add(prompt)
                    messages.add(input)
                    when {
                        "passages" in input -> parseDecision("""{"sources":[{"id":1,"quote":"$quote","summary":"סיכום בדוי"}]}""")
                        "sources" in input -> parseDecision("""{"paragraphs":[{"id":1,"text":"בגיל שלש עשרה מתחייבים במצוות"}]}""")
                        "claims" in input -> parseDecision("""{"supported":[{"id":1,"quote":"$quote"}]}""")
                        else -> parseDecision("""{"action":"search","query":"מונח חלופי"}""")
                    }
                }
            val research = SourceResearch(model, { steps.add(it) }, AssistantOptions(full = true, limit = 1))
            val answer =
                research.run(question, emptyList(), null, listOf(source), "שאלה קודמת") { SourceAnswer(listOf(source)) }
            assertEquals(4, prompts.size)
            assertFalse("טקסט נוסף" in messages[0].toString())
            assertEquals(setOf("question", "passages"), messages[1].keys)
            assertFalse("מונח חלופי" in messages[1].toString())
            assertEquals(setOf("question", "sources"), messages[2].keys)
            assertFalse("סיכום בדוי" in messages[2].toString())
            assertFalse("טקסט נוסף" in messages[2].toString())
            assertEquals(setOf("claims"), messages[3].keys)
            assertEquals(1, answer.paragraphs.size)
            assertEquals(1, steps.last { it.action == SourceAction.VERIFY }.count)
            assertTrue(answer.cards.single().summary == null)
        }

    @Test
    fun verifierCannotApproveWithAnotherSourcesQuoteOrInventNewClaims() =
        runBlocking {
            val other = SourceCard(2, 2, "בראשית", "בראשית ברא אלהים", evidence = "בראשית ברא אלהים")
            val model =
                AssistantModel { _, _, _ ->
                    parseDecision("""{"supported":[{"id":1,"quote":"בראשית ברא אלהים"},{"id":55,"quote":"$quote"}]}""")
                }
            val cards = listOf(source.copy(evidence = quote), other)
            val draft = SourceAnswer(cards, paragraphs = listOf(CitedParagraph(1, "בגיל שלש עשרה מתחייבים במצוות")))
            val result = VerificationAgent(model, {}).check(question, draft)
            assertTrue(result.paragraphs.isEmpty())
            assertEquals(cards, result.cards)
        }

    @Test
    fun explicitRejectionIsNotOverriddenByKeywordFallback() =
        runBlocking {
            val model = AssistantModel { _, _, _ -> parseDecision("""{"sources":[{"id":0}]}""") }
            assertTrue(ClassificationAgent(model, {}).classify("שלש עשרה", listOf(source)).isEmpty())
        }

    @Test
    fun explicitQueriesSkipPlanningAndKeepScopedRequestsIntact() {
        assertEquals("גיל בר מצווה", explicitSourceQuery("מה המקור לגיל בר מצווה?"))
        assertEquals("צדקה", explicitSourceQuery("מצא מקורות על צדקה"))
        assertTrue(explicitSourceQuery("מצא מקורות על צדקה במסכת שבת") == null)
        assertTrue(explicitSourceQuery("מה המקור לפירוש זה?") == null)
    }

    @Test
    fun rewriteDoesNotSeeThePreviousPlansOrPassages() =
        runBlocking {
            val model =
                AssistantModel { _, request, _ ->
                    assertEquals(setOf("question", "calls"), request.keys)
                    parseDecision("""{"query":"שלש עשרה"}""")
                }
            assertEquals("שלש עשרה", SearchAgent(model).rewrite(question, listOf("גיל מצוות")))
        }
}
