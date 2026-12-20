package io.github.kdroidfilter.seforimapp.features.sourceassistant

import kotlin.math.abs

/** Keep the hit inside long paragraphs even when the search engine removed vowel marks. */
internal fun centeredPassage(
    text: String,
    hint: String,
    limit: Int,
): String {
    if (text.length <= limit) return text.trim()
    val fragment = hint.split('…').maxByOrNull { it.length }.orEmpty().trim()
    if (fragment.isEmpty()) return text.take(limit).trim()
    val exact = text.indexOf(fragment)
    val middle =
        if (exact >= 0) {
            exact + fragment.length / 2
        } else {
            val normalized = canonical(text)
            val needle = canonical(fragment)
            val index = normalized.indexOf(needle.take(64))
            if (index < 0) return text.take(limit).trim()
            val position = index + minOf(needle.length, 64) / 2
            var count = 0
            text.indices.firstOrNull { i ->
                if (text[i] !in '\u0591'..'\u05C7' || text[i].category != CharCategory.NON_SPACING_MARK) count++
                count >= position
            } ?: 0
        }
    val start = (middle - limit / 2).coerceIn(0, text.length - limit)
    return text.substring(start, start + limit).trim()
}

internal fun reviewWindow(
    hit: SourceCard,
    lines: List<Pair<Int, SourceCard>>,
    budget: Int,
): List<SourceCard> {
    val center = lines.firstOrNull { it.first == 0 }?.second ?: hit
    val text = centeredPassage(center.excerpt, hit.excerpt, budget)
    val selected = mutableListOf(0 to center.copy(excerpt = text))
    var free = budget - text.length
    val neighbors = lines.filter { it.first != 0 }.sortedBy { abs(it.first) }
    for ((offset, card) in neighbors) {
        if (free < 32) break
        val allowance = if (offset == -1 && neighbors.any { it.first == 1 }) free / 2 else free
        val context = if (offset < 0) card.excerpt.takeLast(allowance) else card.excerpt.take(allowance)
        if (context.isBlank()) continue
        selected.add(offset to card.copy(excerpt = context))
        free -= context.length
    }
    return selected.sortedBy { it.first }.map { it.second }
}

// Batches keep each result with its neighbors, including the original IDs for accurate deep links.
internal fun reviewBatches(
    windows: List<List<SourceCard>>,
    budget: Int,
): List<List<SourceCard>> {
    val batches = mutableListOf<List<SourceCard>>()
    val current = linkedMapOf<Long, SourceCard>()
    var used = 0
    for (window in windows) {
        val cost = window.sumOf { it.excerpt.length + it.title.length + 80 }
        if (current.isNotEmpty() && (used + cost > budget || current.size + window.size > 18)) {
            batches.add(current.values.toList())
            current.clear()
            used = 0
        }
        for (line in window) {
            val previous = current[line.lineId]
            if (previous == null || previous.excerpt.length < line.excerpt.length) current[line.lineId] = line
        }
        used += cost
    }
    if (current.isNotEmpty()) batches.add(current.values.toList())
    return batches
}
