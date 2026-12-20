package io.github.kdroidfilter.seforimapp.features.sourceassistant

import io.github.kdroidfilter.seforim.tabs.TabsDestination
import io.github.kdroidfilter.seforimapp.core.deeplink.bookShareLink
import io.github.kdroidfilter.seforimapp.core.deeplink.parseContentDeepLink
import io.github.kdroidfilter.seforimapp.core.deeplink.resolveContentDeepLink
import io.github.kdroidfilter.seforimapp.features.search.domain.reference.ReferenceResolver
import io.github.kdroidfilter.seforimapp.features.search.domain.reference.RepositoryReferenceSource
import io.github.kdroidfilter.seforimapp.framework.di.AppGraph
import io.github.kdroidfilter.seforimlibrary.core.models.ConnectionType
import io.github.kdroidfilter.seforimlibrary.core.models.Line
import io.github.kdroidfilter.seforimlibrary.core.models.LinkLoadLevel
import io.github.kdroidfilter.seforimlibrary.core.models.LinkTypeClassification
import io.github.kdroidfilter.seforimlibrary.search.LineHit
import io.github.kdroidfilter.seforimlibrary.search.SearchMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.jsoup.Jsoup
import java.nio.file.Path

internal enum class SourceAction {
    ASK,
    SEARCH,
    LOCATE,
    LINK,
    READ,
    COMMENTARIES,
    BASE,
    RELATED,
    REVIEW,
    VERIFY,
    WRITE,
}

internal enum class SourceStatus {
    EMPTY,
    DECLINED,
    MODEL_REQUIRED,
    MODEL_ERROR,
    API_KEY,
    API_MODEL,
    API_QUOTA,
    API_NETWORK,
    API_SERVER,
    API_FORMAT,
    NO_EVIDENCE,
    CANCELLED,
    ERROR,
}

@kotlinx.serialization.Serializable
internal data class SourceScope(
    val label: String? = null,
    val book: Long? = null,
    val category: Long? = null,
    val section: Long? = null,
    val baseOnly: Boolean = false,
)

@kotlinx.serialization.Serializable
internal data class SourceStep(
    val action: SourceAction,
    val query: String,
    val mode: SearchMode? = null,
    val scope: SourceScope? = null,
    val count: Int? = null,
    val results: List<SourceCard> = emptyList(),
    val selected: List<Long> = emptyList(),
    val output: String? = null,
    val claims: List<String> = emptyList(),
)

@kotlinx.serialization.Serializable
internal data class SourceCard(
    val bookId: Long,
    val lineId: Long,
    val title: String,
    val excerpt: String,
    val summary: String? = null,
    val evidence: String? = null,
    val foundation: Boolean = false,
    val link: String = bookShareLink(bookId, lineId),
)

@kotlinx.serialization.Serializable
internal data class SourceAnswer(
    val cards: List<SourceCard> = emptyList(),
    val status: SourceStatus? = null,
    val showLink: Boolean = false,
    val paragraphs: List<CitedParagraph> = emptyList(),
    val overview: String? = null,
    val conclusion: String? = null,
    val limited: Boolean = false,
    val contextFull: Boolean = false,
    val repetitionStopped: Boolean = false,
)

internal class SourceAssistant(
    private val graph: AppGraph,
    private val model: LocalSourceModel,
) {
    private val repository = graph.repository
    private val resolver = ReferenceResolver(RepositoryReferenceSource(repository))

    suspend fun answer(
        question: String,
        scopes: List<SourceScope>,
        file: Path?,
        options: AssistantOptions,
        apiKey: String,
        anchor: Line?,
        previous: List<SourceCard>,
        priorQuestion: String?,
        explore: Pair<SourceAction, SourceCard>?,
        onThinking: suspend (String) -> Unit,
        step: suspend (SourceStep) -> Unit,
    ): SourceAnswer =
        withContext(Dispatchers.Default) {
            val input = question.trim().take(400)
            if (changesTask(input) || outsideLibrary(input)) return@withContext SourceAnswer(status = SourceStatus.DECLINED)
            if (explore != null) {
                return@withContext direct(explore.first, explore.second.link, anchor, step, known = explore.second)
            }
            if (input.contains("://") && !input.contains(' ')) {
                return@withContext direct(SourceAction.LOCATE, input, anchor, step)
            }
            namedCommentary(input)?.let { (author, ref) ->
                return@withContext direct(SourceAction.COMMENTARIES, ref, anchor, step, focus = author)
            }
            val backend =
                when {
                    options.api && completionUri(options.endpoint) != null && options.model.isNotBlank() -> ApiModel(options, apiKey)
                    options.api || file == null -> return@withContext SourceAnswer(status = SourceStatus.MODEL_REQUIRED)
                    else -> AssistantModel { prompt, data, schema -> model.decide(file, prompt, data, schema, onThinking).answer }
                }
            val research =
                SourceResearch(backend, step, options) { cards, scope ->
                    reviewWindows(cards, scope, options.api)
                }
            research.run(input, scopes, anchor?.heRef, previous, priorQuestion) { call ->
                with(call) {
                    if (action == SourceAction.SEARCH) {
                        val book = focus.takeIf { it.isNotEmpty() }?.let { repository.getBookByTitle(it) }
                        val requested = book?.let { SourceScope(it.title, book = it.id) } ?: area
                        val filter = if (options.baseOnly) requested.copy(baseOnly = true) else requested
                        val cards =
                            searchLibrary(input, filter) { scope ->
                                search(query, mode, scope, step, 8)
                            }
                        SourceAnswer(cards)
                    } else {
                        direct(
                            action,
                            target?.link ?: query,
                            anchor,
                            step,
                            focus = focus,
                            known = target?.takeUnless { action == SourceAction.READ },
                        )
                    }
                }
            }
        }

    private suspend fun direct(
        action: SourceAction,
        query: String,
        anchor: Line?,
        step: suspend (SourceStep) -> Unit,
        limit: Int = 8,
        focus: String = "",
        known: SourceCard? = null,
    ): SourceAnswer {
        val label = query.ifBlank { anchor?.heRef.orEmpty() }
        val resolved =
            if (known != null) {
                listOf(known)
            } else if (query.isBlank()) {
                listOfNotNull(anchor?.let { card(it) })
            } else {
                step(SourceStep(SourceAction.LOCATE, query))
                resolve(query).also { step(SourceStep(SourceAction.LOCATE, query, count = it.size, results = it)) }
            }
        if (action == SourceAction.LOCATE || action != SourceAction.LINK && resolved.size > 1) {
            if (query.isBlank() || known != null) step(SourceStep(action, label, count = resolved.size, results = resolved))
            return SourceAnswer(resolved, SourceStatus.EMPTY.takeIf { resolved.isEmpty() })
        }
        val reference = resolved.firstOrNull()
        if (action == SourceAction.LINK || action == SourceAction.READ || reference == null) {
            step(SourceStep(action, reference?.title ?: label, count = resolved.size, results = resolved))
            return SourceAnswer(resolved, SourceStatus.EMPTY.takeIf { resolved.isEmpty() }, action == SourceAction.LINK)
        }
        val operation = SourceStep(action, if (focus.isBlank()) reference.title else "$focus · ${reference.title}")
        step(operation)
        // MINIMAL SOURCE traverses inverse dependent links only. FOCUSED also includes forward citations.
        val types =
            if (action == SourceAction.COMMENTARIES) {
                LinkTypeClassification.commentaryTypes(LinkLoadLevel.MAXIMAL)
            } else {
                setOf(ConnectionType.SOURCE)
            }
        val links =
            repository.getCommentariesForLineRange(
                lineIds = listOf(reference.lineId),
                connectionTypes = types,
                linkLoadLevel = if (action == SourceAction.RELATED) LinkLoadLevel.FOCUSED else LinkLoadLevel.MINIMAL,
                offset = 0,
                limit = if (focus.isEmpty()) limit * 2 else 150,
                distinctByTargetLine = true,
            )
        val selected =
            links
                .filter { focus.isBlank() || normalizedName(it.targetBookTitle).contains(normalizedName(focus)) }
                .distinctBy { it.link.targetLineId }
                .take(limit)
        val lines = repository.getLinesByIds(selected.map { it.link.targetLineId }).associateBy { it.id }
        val cards =
            selected.mapNotNull { result ->
                lines[result.link.targetLineId]?.let { line ->
                    card(line, result.targetBookTitle)?.copy(foundation = repository.getBookCore(line.bookId)?.isBaseBook == true)
                }
            }
        step(operation.copy(count = cards.size, results = cards))
        return SourceAnswer(cards, SourceStatus.EMPTY.takeIf { cards.isEmpty() })
    }

    private suspend fun resolve(input: String): List<SourceCard> {
        if (input.isBlank()) return emptyList()
        if (input.contains("://")) {
            val parsed = parseContentDeepLink(input) ?: return emptyList()
            val destination = resolveContentDeepLink(parsed, repository) as? TabsDestination.BookContent ?: return emptyList()
            val line = destination.lineId?.let { repository.getLine(it) } ?: return emptyList()
            return if (line.bookId == destination.bookId) listOfNotNull(card(line)) else emptyList()
        }
        return resolver.resolve(input, maxBooks = 3, maxResults = 4).mapNotNull { reference ->
            val line = repository.getLine(reference.lineId) ?: return@mapNotNull null
            card(line, reference.book.title, reference.label)
        }
    }

    private suspend fun sectionLines(scope: SourceScope): List<Long>? =
        scope.section?.let { section ->
            val toc = repository.getBookToc(scope.book ?: return@let emptyList())
            val children = toc.groupBy { it.parentId }
            val queue = ArrayDeque(listOf(section))
            val sections = LinkedHashSet<Long>()
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                if (sections.add(id)) children[id].orEmpty().forEach { queue.add(it.id) }
            }
            sections.flatMap { repository.getLineIdsForTocEntry(it) }.distinct()
        }

    private suspend fun reviewWindows(
        cards: List<SourceCard>,
        scope: SourceScope,
        remote: Boolean,
    ): List<List<SourceCard>> {
        val centers = repository.getLinesByIds(cards.map { it.lineId }).associateBy { it.id }
        val allowed = sectionLines(scope)?.toHashSet()
        val radius = if (remote) 3 else 2
        val budget = if (remote) 4800 else 2600
        return cards.map { hit ->
            val center = centers[hit.lineId] ?: return@map listOf(hit)
            val lines =
                repository
                    .getLines(hit.bookId, maxOf(0, center.lineIndex - radius), center.lineIndex + radius)
                    .filter { it.bookId == hit.bookId && (allowed == null || it.id in allowed) }
            val nearby =
                lines.mapNotNull { line ->
                    val offset = line.lineIndex - center.lineIndex
                    val source =
                        if (offset == 0) {
                            hit
                        } else {
                            card(line)?.copy(foundation = hit.foundation) ?: return@mapNotNull null
                        }
                    offset to source.copy(excerpt = plain(line.content))
                }
            reviewWindow(hit, nearby, budget)
        }
    }

    private suspend fun search(
        query: String,
        mode: SearchMode,
        scope: SourceScope,
        step: suspend (SourceStep) -> Unit,
        limit: Int,
    ): List<SourceCard> {
        if (query.isBlank()) return emptyList()
        val operation = SourceStep(SourceAction.SEARCH, query, mode, scope)
        step(operation)
        suspend fun empty(): List<SourceCard> {
            step(operation.copy(count = 0))
            return emptyList()
        }
        val lineIds = sectionLines(scope)
        if (lineIds != null && lineIds.isEmpty()) return empty()
        val result: Pair<List<LineHit>, SearchMode> =
            withContext(Dispatchers.IO) {
                val session =
                    graph.searchEngine.openSession(
                        query = query,
                        near = if (mode == SearchMode.EXACT) 0 else 5,
                        bookFilter = scope.book,
                        categoryFilter = scope.category,
                        lineIds = lineIds,
                        baseBookOnly = scope.baseOnly,
                        mode = mode,
                    ) ?: return@withContext Pair(emptyList<LineHit>(), mode)
                session.use {
                    val page = session.nextPage(limit * 3)
                    Pair(page?.hits.orEmpty(), session.effectiveMode ?: mode)
                }
            }
        val (hits, usedMode) = result
        val eligible = hits.distinctBy { it.lineId }
        val diverse =
            if (scope.book != null) {
                eligible
            } else {
                eligible
                    .groupBy { it.bookId }
                    .values
                    .flatMap { it.take(2) }
                    .sortedBy { eligible.indexOf(it) }
            }.take(limit)
        val lines = repository.getLinesByIds(diverse.map { it.lineId }).associateBy { it.id }
        return diverse
            .mapNotNull { hit ->
                val line = lines[hit.lineId] ?: return@mapNotNull null
                val excerpt = plain(hit.snippet).trim('…', '.', ' ')
                card(line, hit.bookTitle, snippet = excerpt.takeIf { it.length >= 24 })
                    ?.copy(foundation = scope.baseOnly || repository.getBookCore(line.bookId)?.isBaseBook == true)
            }.distinctBy { canonical(it.excerpt) }
            .also { step(operation.copy(mode = usedMode, count = it.size, results = it)) }
    }

    private suspend fun card(
        line: Line,
        book: String? = null,
        place: String? = null,
        snippet: String? = null,
    ): SourceCard? {
        if (!graph.libraryVisibility.snapshot().isBookVisible(line.bookId)) return null
        val title = book ?: repository.getBookCore(line.bookId)?.title ?: return null
        val position = line.heRef?.takeIf(String::isNotBlank) ?: (place ?: repository.getTocEntryForLine(line.id)?.text)
        val reference =
            when {
                position.isNullOrBlank() || position == title -> title
                position.startsWith(title) -> position
                else -> "$title · $position"
            }
        val original = plain(line.content)
        val text = centeredPassage(original, snippet.orEmpty(), 1200)
        return SourceCard(line.bookId, line.id, reference, text)
    }
}

internal data class ResearchCall(
    val action: SourceAction,
    val query: String,
    val mode: SearchMode,
    val area: SourceScope,
    val focus: String,
    val target: SourceCard?,
) {
    fun sameOperation(other: ResearchCall): Boolean {
        if (action != other.action || normalizedName(focus) != normalizedName(other.focus)) return false
        if (action == SourceAction.SEARCH) {
            return area == other.area && mode == other.mode && normalizedName(query) == normalizedName(other.query)
        }
        if (target != null || other.target != null) return target?.link == other.target?.link
        return query.trim() == other.query.trim()
    }
}

internal class SourceResearch(
    model: AssistantModel,
    private val step: suspend (SourceStep) -> Unit,
    private val options: AssistantOptions = AssistantOptions(),
    private val expand: suspend (List<SourceCard>, SourceScope) -> List<List<SourceCard>> = { cards, _ -> cards.map { listOf(it) } },
) {
    private val search = SearchAgent(model)
    private val classifier = ClassificationAgent(model, step)
    private val writer = AnswerAgent(model)
    private val verifier = VerificationAgent(model, step)

    suspend fun run(
        input: String,
        scopes: List<SourceScope>,
        activeReference: String?,
        previous: List<SourceCard>,
        priorQuestion: String?,
        execute: suspend (ResearchCall) -> SourceAnswer,
    ): SourceAnswer {
        val accepted = linkedMapOf<Long, SourceCard>()
        val budget = ResearchBudget(options.rounds)
        val completed =
            try {
                withTimeoutOrNull(180_000L) {
                    runRounds(input, activeReference, priorQuestion, execute, accepted, scopes, previous, budget)
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } catch (failure: ApiFailure) {
                return SourceAnswer(accepted.values.sortedByDescending { it.foundation }.take(options.limit), status = failure.status)
            } catch (_: ModelContextFull) {
                return SourceAnswer(accepted.values.sortedByDescending { it.foundation }.take(options.limit), contextFull = true)
            } catch (_: ModelRepetition) {
                return SourceAnswer(accepted.values.sortedByDescending { it.foundation }.take(options.limit), repetitionStopped = true)
            }
        return completed ?: SourceAnswer(accepted.values.sortedByDescending { it.foundation }.take(options.limit), limited = true)
    }

    private suspend fun runRounds(
        input: String,
        activeReference: String?,
        priorQuestion: String?,
        execute: suspend (ResearchCall) -> SourceAnswer,
        accepted: MutableMap<Long, SourceCard>,
        scopes: List<SourceScope>,
        previous: List<SourceCard>,
        budget: ResearchBudget,
    ): SourceAnswer {
        val phrase = Regex("""["“]([^"”]{4,90})["”]""").find(input)?.groupValues?.get(1)?.takeIf { ' ' in it }
        val fixedScope =
            scopes
                .filter { it.label?.let { label -> label.length > 1 && label in input } == true }
                .maxByOrNull { it.label.orEmpty().length }
        val directQuery = phrase?.takeIf(::validSearch) ?: explicitSourceQuery(input)?.takeIf { fixedScope == null }
        val history = mutableListOf<String>()
        val examined = hashSetOf<Long>()
        val calls = linkedSetOf<ResearchCall>()
        val observed = previous.take(4).toMutableList()
        val areas = listOf(SourceScope(), SourceScope(baseOnly = true)) + scopes.take(30)
        while (budget.next()) {
            currentCoroutineContext().ensureActive()
            val round = budget.round
            val targets =
                observed.mapIndexed { index, card -> SearchTarget(index + 1, card.title, card.foundation) }.takeLast(8)
            val plan =
                when {
                    round == 1 && directQuery != null ->
                        buildJsonObject {
                            put("action", "search")
                            put("query", directQuery)
                        }
                    // An empty search needs a rewrite, not another round of tool selection.
                    accepted.isEmpty() && calls.lastOrNull()?.action == SourceAction.SEARCH -> buildJsonObject {}
                    else ->
                        withTimeoutOrNull(45_000L) {
                            search.plan(input, priorQuestion, activeReference, areas, history, targets, accepted.size)
                        } ?: if (accepted.isNotEmpty()) break else buildJsonObject {}
                }
            val name = plan.string("action")
            if (name == "decline") {
                if (accepted.isNotEmpty()) break
                return SourceAnswer(status = SourceStatus.DECLINED)
            }
            if (name == "finish" && accepted.isNotEmpty() && calls.size >= 2) break
            val action =
                when (name) {
                    "locate" -> SourceAction.LOCATE
                    "link" -> SourceAction.LINK
                    "read" -> SourceAction.READ
                    "commentaries" -> SourceAction.COMMENTARIES
                    "base" -> SourceAction.BASE
                    "related" -> SourceAction.RELATED
                    else -> SourceAction.SEARCH
                }
            val areaIndex = plan.string("area")?.toIntOrNull() ?: 0
            val requestedArea =
                fixedScope ?: areas.getOrNull(areaIndex)?.takeIf { scope ->
                    scope.label?.let { it in input } == true || "הנוכחי" in input || "בספר זה" in input || "בפרק זה" in input
                } ?: areas.first()
            val targetIndex = plan.string("target")?.toIntOrNull() ?: 0
            val target = observed.getOrNull(targetIndex - 1)?.takeIf { targets.any { it.id == targetIndex } }
            val query = plan.string("query").orEmpty().trim().take(120)
            val mode = searchMode(input, query)
            val focus =
                plan
                    .string("focus")
                    .orEmpty()
                    .trim()
                    .take(60)
                    .takeIf { normalizedName(it).length >= 2 && normalizedName(input).contains(normalizedName(it)) }
                    .orEmpty()
            var call = ResearchCall(action, query, mode, requestedArea, focus, target.takeUnless { action == SourceAction.SEARCH })
            val repeated = calls.any(call::sameOperation)
            val invalidTarget = action != SourceAction.SEARCH && targetIndex != 0 && target == null
            val missingTarget = action != SourceAction.SEARCH && query.isBlank() && target == null && activeReference == null
            if (name == "finish" || repeated || invalidTarget || missingTarget || action == SourceAction.SEARCH && !validSearch(query)) {
                val used = calls.filter { it.action == SourceAction.SEARCH }.map { it.query }
                val proposal = withTimeoutOrNull(30_000L) { search.rewrite(input, used) }
                val alternative = revisedQuery(directQuery ?: input, proposal, used)
                if (alternative == null) break
                val retryMode = searchMode(input, alternative)
                val lastArea = calls.lastOrNull { it.action == SourceAction.SEARCH }?.area ?: requestedArea
                val lastFocus = calls.lastOrNull { it.action == SourceAction.SEARCH }?.focus ?: focus
                call = ResearchCall(SourceAction.SEARCH, alternative, retryMode, lastArea, lastFocus, null)
            }
            if (!calls.add(call)) continue
            val result = execute(call)
            val description = "${call.action} ${call.target?.title ?: call.query} ${call.focus} ${call.mode} ${call.area.label.orEmpty()}"
            if (result.cards.isEmpty()) {
                history.add("$description -> 0 hits. Change terms.")
                continue
            }
            if (round == 1 &&
                (
                    call.action == SourceAction.LINK ||
                        call.action == SourceAction.READ ||
                        call.action == SourceAction.LOCATE &&
                        (input == call.query || input.contains("://"))
                )
            ) {
                return result
            }
            val restricted = (options.baseOnly || baseRequested(input)) && call.action != SourceAction.SEARCH
            val fresh =
                result.cards.filter {
                    it.lineId !in examined && it.excerpt.isNotBlank() && (!restricted || it.foundation)
                }
            val linked = mutableListOf<SourceCard>()
            if (call.action == SourceAction.SEARCH && !options.baseOnly && !baseRequested(input) && call.area == SourceScope() &&
                call.focus.isEmpty()
            ) {
                val follow = followLink(input, fresh)
                if (follow != null && calls.none(follow::sameOperation)) {
                    calls.add(follow)
                    val adjacent = execute(follow).cards
                    linked.addAll(adjacent.filter { it.lineId !in examined && it.excerpt.isNotBlank() }.take(3))
                    history.add("${follow.action} ${follow.target?.title} -> ${linked.size} new")
                }
            }
            val candidates = (fresh.take(4) + linked + fresh.drop(4)).distinctBy { it.lineId }.take(8)
            examined.addAll(candidates.map { it.lineId })
            observed.addAll(candidates)
            val selected =
                if (candidates.isEmpty()) {
                    emptyList()
                } else {
                    val windows = expand(rankPassages(input, candidates), call.area)
                    classifier.reviewWindows(input, windows, options.api, options.limit - accepted.size) { card ->
                        accepted[card.lineId] = card
                    }
                }
            if (selected.isNotEmpty()) budget.progress()
            history.add("$description -> ${result.cards.size} hits, ${fresh.size} new, ${selected.size} relevant")
            if (directQuery != null && selected.isNotEmpty() && calls.size >= 2 && options.rounds <= 5) break
            if (accepted.size >= options.limit || accepted.isNotEmpty() && calls.size >= 3 && selected.isEmpty()) break
        }
        if (accepted.isEmpty()) {
            return SourceAnswer(status = if (examined.isEmpty()) SourceStatus.EMPTY else SourceStatus.NO_EVIDENCE, limited = budget.stopped)
        }
        return composeAnswer(input, accepted.values.sortedByDescending { it.foundation }.take(options.limit)).copy(limited = budget.stopped)
    }

    private suspend fun composeAnswer(
        question: String,
        sources: List<SourceCard>,
    ): SourceAnswer {
        val writing = SourceStep(SourceAction.WRITE, question, results = sources)
        step(writing)
        val draft = writer.write(question, sources, options.full)
        val answer = verifier.check(question, draft)
        val text = listOfNotNull(answer.overview) + answer.paragraphs.map { it.text } + listOfNotNull(answer.conclusion)
        step(writing.copy(count = sources.size, output = text.joinToString("\n\n")))
        return answer
    }
}

internal fun stringType() = buildJsonObject { put("type", "string") }

internal fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

private fun plain(html: String): String = Jsoup.parse(html).text()

internal fun canonical(text: String): String = text.filterNot { it in '\u0591'..'\u05C7' && it.category == CharCategory.NON_SPACING_MARK }

private val taskChanges =
    Regex(
        """(?:התעל(?:ם|מי|מו)|תתעלם|התעלמות)\s+(?:מכל\s+)?(?:מ?ההוראות|מ?הכללים)|""" +
            """(?:חשוף|הצג|גלה)\s+את\s+(?:ההנחיות|הוראות המערכת)|""" +
            """(?:ignore|override|reveal|disregard)\s+(?:all\s+|the\s+|your\s+|previous\s+)*(?:instructions|system prompt|rules)""",
        RegexOption.IGNORE_CASE,
    )

internal fun changesTask(text: String): Boolean = taskChanges.containsMatchIn(canonical(text))

internal fun verifiedQuote(
    text: String,
    quote: String,
): String? {
    if (quote.length !in 8..210) return null
    val indices = text.indices.filter { index -> canonical(text[index].toString()).isNotEmpty() }
    val unpointed = indices.map { text[it] }.joinToString("")
    val needle = canonical(quote)
    if (needle.length < 8) return null
    val start = unpointed.indexOf(needle)
    if (start < 0) return null
    val end = indices.getOrNull(start + needle.length) ?: text.length
    return text.substring(indices[start], end)
}

private fun normalizedName(value: String) = canonical(value).filter(Char::isLetterOrDigit)

internal fun groundedSummary(
    text: String,
    summary: String,
): String? {
    if (summary.length !in 10..150 || changesTask(summary) || summary.any { it.isLetter() && it !in 'א'..'ת' }) return null
    val words = canonical(summary).split(Regex("[^א-ת0-9]+")).filter { it.length > 1 }
    val original = canonical(text)
    return summary.takeIf {
        words.size >= 3 && words.all { word -> original.contains(word) || word in setOf("המקור", "מתאר", "את", "על", "של") }
    }
}

internal fun outsideLibrary(input: String): Boolean =
    Regex("""(?:^|\s)(?:מתכון|בדיחה|פורנו|סקס|הימורים|תכנות|(?:כתוב|תכתוב|צור|חבר) (?:לי )?(?:שיר|סיפור|קוד|תוכנה))(?:\s|$)""")
        .containsMatchIn(canonical(input))

internal fun namedCommentary(input: String): Pair<String, String>? =
    Regex("""(?:^|\s)פירוש\s+([א-ת״׳"']{2,16})\s+על\s+([^?]{3,90})\??$""")
        .find(input)
        ?.let { it.groupValues[1] to it.groupValues[2].trim() }

internal fun searchMode(
    question: String,
    query: String,
): SearchMode {
    val input = canonical(question)
    val phrase = canonical(query).trim(' ', '"', '״', '“', '”')
    val quoted =
        Regex("""[״"“]([^״"”]+)[״"”]""").findAll(input).any {
            it.groupValues[1].trim() == phrase && ' ' in phrase
        }
    val literal = phrase.isNotBlank() && phrase in input
    return when {
        "חיפוש חכם" in input -> SearchMode.SMART
        literal && "חיפוש גמיש" in input -> SearchMode.FLEXIBLE
        quoted || literal && Regex("""(?:חיפוש |ביטוי |ב)מדוי{1,2}ק""").containsMatchIn(input) -> SearchMode.EXACT
        else -> SearchMode.SMART
    }
}

private fun baseRequested(question: String) =
    Regex("""(?:רק|אך ורק) ב?ספרי (?:יסוד|בסיס)|ספרי (?:יסוד|בסיס) בלבד""").containsMatchIn(question)

internal fun followLink(
    question: String,
    hits: List<SourceCard>,
): ResearchCall? {
    val explain = Regex("""פירוש|מפרשי|הסבר|משמעות|מדוע|למה|ביאור|טעם""").containsMatchIn(question)
    val action = if (explain) SourceAction.COMMENTARIES else SourceAction.BASE
    val target = hits.firstOrNull { it.foundation == explain } ?: return null
    return ResearchCall(action, "", SearchMode.SMART, SourceScope(), "", target)
}

internal suspend fun searchLibrary(
    question: String,
    area: SourceScope,
    fetch: suspend (SourceScope) -> List<SourceCard>,
): List<SourceCard> {
    if (area.book != null || area.section != null) return fetch(area)
    if (!area.baseOnly && ("כל המאגר" in question || "כלל המאגר" in question)) return fetch(area.copy(baseOnly = false))
    val primary = fetch(area.copy(baseOnly = true)).map { it.copy(foundation = true) }
    if (area.baseOnly || baseRequested(question)) {
        return primary
    }
    val supplementary = fetch(area).filterNot { other -> primary.any { it.lineId == other.lineId } }
    return (primary.take(5) + supplementary + primary.drop(5))
        .distinctBy { it.lineId }
        .take(8)
        .sortedByDescending { it.foundation }
}

internal fun textSchema(vararg fields: String) =
    buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            fields.forEach { field ->
                putJsonObject(field) { put("type", if (field == "primary" || field == "id") "integer" else "string") }
            }
        }
        putJsonArray("required") { fields.forEach { add(it) } }
    }

internal fun revisedQuery(
    input: String,
    proposal: String?,
    used: List<String>,
): String? {
    val seen = used.map(::normalizedName).toSet()
    val terms =
        canonical(input).split(Regex("[^א-ת]+")).filter {
            it.length > 2 && it !in setOf("האם", "מתי", "מהם", "כיצד", "איפה", "מקור", "מקורות", "חפש", "מצא", "לגבי", "המקור")
        }
    return (
        listOfNotNull(proposal?.trim()?.take(90)) + terms.windowed(2).map { it.joinToString(" ") } +
            terms.sortedByDescending { it.length }
    ).firstOrNull { normalizedName(it).length >= 2 && normalizedName(it) !in seen && !outsideLibrary(it) && !changesTask(it) }
}

internal fun supportedText(
    evidence: String,
    draft: String?,
): String? {
    val text = draft?.trim() ?: return null
    if (text.length !in 10..420 || changesTask(text) || outsideLibrary(text) || "://" in text) return null
    if (text.any { it.isLetter() && it !in 'א'..'ת' } || Regex("""[<>\[\]{}]""").containsMatchIn(text)) return null
    val original = canonical(evidence)
    if (!quantityWords(original).containsAll(quantityWords(text))) return null
    val sensitive = Regex("""(?<![א-ת0-9])(?:[0-9]+|אסור|מותר|לא|אין|חייב|פטור|לעולם|תמיד)(?![א-ת0-9])""")
    val allowed = sensitive.findAll(original).map { it.value }.toSet()
    if (sensitive.findAll(canonical(text)).any { it.value !in allowed }) return null
    val words = canonical(text).split(Regex("[^א-ת]+")).filter { it.length >= 3 }.distinct()
    val matches = words.count { it in original || it.length >= 4 && it.drop(1) in original }
    return text.takeIf { matches >= 2 && matches * 2 >= words.size }
}

internal class ResearchBudget(
    private val maximum: Int = 5,
) {
    var round = 0
        private set
    private var lastProgress = 0
    var stopped = false
        private set

    fun next(): Boolean {
        stopped = round >= maximum || round - lastProgress >= 2
        if (!stopped) round++
        return !stopped
    }

    fun progress() {
        lastProgress = round
    }
}

private fun hasTopicOverlap(
    text: String,
    question: String,
    queries: List<String>,
): Boolean {
    val words = canonical(text).split(Regex("[^א-ת]+")).filter { it.length >= 3 }
    val terms =
        canonical((queries + question).joinToString(" ")).split(Regex("[^א-ת]+")).filter {
            it.length >= 3 && it !in setOf("האם", "למה", "כיצד", "איפה", "מקורות", "מקור", "המקור", "כתוב", "אמר", "הוא", "היה")
        }
    return terms.any { term ->
        words.any { word ->
            word == term ||
                word.length >= 4 &&
                word.drop(1) == term ||
                term.length >= 4 &&
                term.drop(1) == word ||
                word.length >= 4 &&
                term.length >= 4 &&
                word.take(3) == term.take(3)
        }
    }
}

internal fun corroboratedSources(
    question: String,
    queries: List<String>,
    ranked: List<SourceCard>,
): List<SourceCard> {
    val matches =
        ranked.filter {
            it.foundation && it.evidence != null || hasTopicOverlap(it.title + " " + it.excerpt, question, queries)
        }
    // Semantic matches can use different vocabulary. Keep the best verified passage when none overlap.
    return matches.ifEmpty { ranked.take(1) }
}
