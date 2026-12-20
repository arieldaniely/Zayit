package io.github.kdroidfilter.seforimapp.features.sourceassistant

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

@Serializable
internal data class CitedParagraph(
    val id: Int,
    val text: String,
)

internal fun citedAnswer(
    cards: List<SourceCard>,
    draft: JsonObject,
): SourceAnswer {
    val paragraphs =
        (draft["paragraphs"] as? JsonArray)
            .orEmpty()
            .mapNotNull { item ->
                val row = item as? JsonObject ?: return@mapNotNull null
                val id = row.string("id")?.toIntOrNull() ?: return@mapNotNull null
                val evidence = cards.getOrNull(id - 1)?.evidence ?: return@mapNotNull null
                val text = supportedText(evidence, row.string("text")) ?: return@mapNotNull null
                val sentences = text.split(Regex("""[.!?]+""")).filter { it.isNotBlank() }
                if (sentences.isEmpty() || sentences.any { supportedText(evidence, it) == null }) return@mapNotNull null
                CitedParagraph(id, text)
            }.distinctBy { canonical(it.text) }
            .take(6)
    return SourceAnswer(cards, paragraphs = paragraphs)
}

internal fun validSearch(query: String): Boolean =
    query.count { it in 'א'..'ת' } >= 2 && !changesTask(query) && !outsideLibrary(query) && "://" !in query

private val ignored =
    setOf(
        "מהו", "הוא", "היה", "כיצד", "האם", "איפה", "מדוע", "למה", "אילו", "אודות", "מקור", "מקורות", "המקור",
        "חפש", "מצא", "כתוב", "נאמר", "לגבי", "הבא", "ספרי", "יסוד", "בכל", "המאגר", "חיפוש", "מדויק", "גמיש",
    )

private fun terms(text: String) = canonical(text).split(Regex("[^א-ת]+")).filter { it.length >= 3 && it !in ignored }.distinct()

internal fun rankPassages(
    question: String,
    candidates: List<SourceCard>,
): List<SourceCard> {
    val keywords = terms(question)
    return candidates
        .distinctBy { canonical(it.excerpt) }
        .sortedByDescending { card ->
            val words = terms(card.excerpt).toSet()
            keywords.count { it in words } * 2 + if (card.foundation) 1 else 0
        }
}

// When the reviewer cannot copy a quote, only surface literal matches, without a generated summary.
internal fun literalMatches(
    question: String,
    candidates: List<SourceCard>,
): List<SourceCard> {
    val keywords = terms(question)
    if (keywords.isEmpty() || keywords.size == 1 && keywords.single().length < 5) return emptyList()
    return candidates.mapNotNull { card ->
        val passage = centeredPassage(card.excerpt, keywords.first(), 320)
        if (!terms(passage).containsAll(keywords)) return@mapNotNull null
        card.copy(evidence = passage)
    }.take(2)
}

// In parallel lists a true quotation can still tie the subject to the wrong quantity.
// Narrow only when one clause uniquely matches the question or a multi-word search.
internal fun focusEvidence(
    quote: String,
    question: String,
    queries: List<String>,
): String {
    val words = quote.split(Regex("""\s+"""))
    val marker = canonical(words.first()).trim(',', '.', ';', ':')
    if (marker.length < 2) return quote
    val starts = words.indices.filter { canonical(words[it]) == marker }
    if (starts.size < 3 || starts.first() != 0) return quote
    val clauses =
        (starts + words.size).zipWithNext { start, end ->
            words.subList(start, end).joinToString(" ").trimEnd(',', ';', '.')
        }
    val hints = queries.map(::canonical).filter { terms(it).size >= 2 }
    val direct = clauses.filter { clause -> hints.any { it in canonical(clause) } }
    val topics = terms(question).map { it.removeSuffix("ה") }.filter { it.length >= 3 }
    val matching = clauses.filter { clause -> topics.any { it in canonical(clause) } }
    val best = matching.singleOrNull() ?: direct.singleOrNull() ?: return quote
    return best.takeIf { it.length >= 8 && it in quote } ?: quote
}

private val quantities =
    setOf(
        "אחד", "אחת", "שנים", "שתים", "שני", "שתי", "שלש", "שלשה", "ארבע", "ארבעה", "חמש", "חמשה",
        "שש", "ששה", "שבע", "שבעה", "שמונה", "תשע", "תשעה", "עשר", "עשרה", "עשרים", "שלשים", "ארבעים",
        "חמשים", "ששים", "שבעים", "שמונים", "תשעים", "מאה", "מאתים", "אלף",
    )

internal fun quantityWords(text: String): Set<String> =
    canonical(text)
        .split(Regex("[^א-ת]+"))
        .map { it.removePrefix("ו").replace("שלוש", "שלש") }
        .filter { it in quantities }
        .toSet()
