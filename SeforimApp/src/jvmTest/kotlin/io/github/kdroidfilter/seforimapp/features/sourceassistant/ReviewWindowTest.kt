package io.github.kdroidfilter.seforimapp.features.sourceassistant

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReviewWindowTest {
    private val hit = SourceCard(1, 50, "פרק א", "המילים שבחיפוש")
    private val quote = "בן שלש עשרה למצוות"
    private val next = SourceCard(1, 51, "פרק ב", "הקדמה ".repeat(100) + quote)

    @Test
    fun relevantTextBeyondOriginalSnippetRetainsItsOwnLink() =
        runBlocking {
            val window = reviewWindow(hit, listOf(0 to hit, 1 to next), 2600)
            val steps = mutableListOf<SourceStep>()
            val model =
                AssistantModel { _, data, _ ->
                    assertTrue(quote in data.toString())
                    parseDecision("""{"sources":[{"id":2,"quote":"$quote"}]}""")
                }
            val classifier = ClassificationAgent(model) { steps.add(it) }
            val result = classifier.reviewWindows("מהו גיל המצוות", listOf(window), false, 1)
            assertEquals(next.link, result.single().link)
            assertEquals(quote, result.single().evidence)
            assertEquals(next.excerpt, steps.last().results.last().excerpt)
        }

    @Test
    fun centeredWindowsPreservePointingAndTextAroundTheHit() {
        val text = "פתיחה ".repeat(400) + "בְּרֵאשִׁית בָּרָא" + " סיום".repeat(400)
        val excerpt = centeredPassage(text, "בראשית ברא", 1200)
        assertTrue("בְּרֵאשִׁית בָּרָא" in excerpt)
        assertTrue(excerpt.startsWith("פתיחה") || "פתיחה" in excerpt)
        assertTrue("סיום" in excerpt)
        assertTrue(excerpt.length <= 1200)
    }

    @Test
    fun groupingPreservesContextAndBudget() {
        val previous = SourceCard(1, 49, "קודם", "קודם ".repeat(500))
        val window = reviewWindow(hit, listOf(-1 to previous, 0 to hit, 1 to next), 1800)
        assertEquals(listOf(49L, 50L, 51L), window.map { it.lineId })
        assertTrue(window.sumOf { it.excerpt.length } <= 1800)
        assertFalse(window[2].excerpt.isBlank())
        assertEquals(2, reviewBatches(listOf(window, window), 2000).size)
    }
}
