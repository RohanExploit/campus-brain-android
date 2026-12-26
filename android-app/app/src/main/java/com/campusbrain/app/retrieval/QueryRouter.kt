package com.campusbrain.app.retrieval

import com.campusbrain.app.answer.AnswerComposer
import com.campusbrain.app.answer.CloudAnswer
import com.campusbrain.app.data.AnswerResult
import com.campusbrain.app.data.BrainDb
import com.campusbrain.app.data.RetrievedChunk
import com.campusbrain.app.data.Route
import com.campusbrain.app.data.Source
import com.campusbrain.app.pack.OrgPack
import kotlinx.coroutines.runBlocking

/**
 * On-device port of retrieval/router.py.
 *
 * The backend classifies in three stages: deterministic rules, then an Ollama
 * call, then FACT on any exception. There is no Ollama on a phone, so stage two
 * is replaced rather than dropped -- dropping it would make LOCAL and GLOBAL
 * unreachable. What survives unchanged is the shape: rules first, a fallible
 * middle, and FACT as the answer to "I am not sure".
 */
class QueryRouter(
    private val db: BrainDb,
    private val hybrid: HybridSearch,
    private val tabular: TabularQueries,
    private val graph: GraphTraverse,
    private val prototypes: RoutePrototypes?,
    // Null in any environment that has not wired a Context in yet (e.g. a
    // plain unit test constructing QueryRouter directly). A null cloud
    // client behaves exactly like a cloud call that always fails: the
    // existing abstention text, unchanged.
    private val cloud: CloudAnswer? = null,
    /** Whose corpus this is. Everything organization-specific comes from here. */
    private val pack: OrgPack = OrgPack.college,
    /** Reads the organization's tables. See [RecordsEngine.forPack]. */
    private val records: RecordsEngine = StudentRecords(tabular),
    /** Picks the line that answers. Null without the search model. */
    private val reader: EvidenceReader? = null,
) {

    /**
     * The corpus's own vocabulary, for the off-topic check in
     * [com.campusbrain.app.answer.AnswerCheck.unsupportedSubject].
     *
     * Lazy because it is a scan per distinct word and a router that only ever
     * answers TABULAR questions never needs one, and held here rather than
     * inside AnswerComposer because that object is deliberately stateless and
     * database-free.
     */
    private val vocabulary by lazy { CorpusWords(db) }

    /**
     * Rebuilt only when the user's own documents change, which is what the
     * cheap signature beside it is for.
     */
    private var repairer: Pair<String, QuestionRepair>? = null

    @Synchronized
    private fun repairer(): QuestionRepair {
        val signature = hybrid.userChunkSignature()
        repairer?.let { (seen, r) -> if (seen == signature) return r }
        return RepairWords.build(db, hybrid, pack).also { repairer = signature to it }
    }

    fun answer(rawQuery: String): AnswerResult {
        // Blank input must be rejected BEFORE routing. Left to fall through it
        // matches no rule, lands on TABULAR's roster branch, and prints every
        // student's name on screen. api/main.py:288-291 guards the same way.
        val typed = rawQuery.trim()
        if (typed.isEmpty()) {
            return AnswerResult(Route.FACT, pack.messages.blank)
        }

        // The documents, the rules and the search model are all English, so
        // Hindi, Marathi and misspellings are turned into English first. A
        // failure here must never cost the question.
        val repaired = runCatching { repairer().repair(typed) }.getOrNull()
        val query = repaired?.text ?: typed
        val repairTrace = if (query == typed) emptyList() else listOf("question_repair" to query)

        // A question that is really two questions is split before anything
        // else looks at it. Doing this AFTER template matching would be worse
        // than useless: "how many students failed and what is the pass
        // percentage" matches pass_percentage, the constraint guard would then
        // see an unevaluated fail filter and caveat a figure that a second
        // template answers exactly.
        val parts = CompoundQuestion.split(query)
        // The reader handles two questions about documents itself, and knows what
        // the first was about when it looks for the second. Only when it finds
        // one line or none, or when a half is for the tables, is each half asked
        // from the start.
        val whole = if (parts.size > 1 && reader != null && parts.none { classify(it).first == Route.TABULAR }) {
            answerSingle(query, repairTrace.toMutableList(), allowCloud = true).also {
                if (!it.abstained && '\n' in it.answer.trim()) return it
            }
        } else null
        if (parts.size > 1) answerCompound(parts)?.let { return it.copy(trace = repairTrace + it.trace) }
        return whole ?: answerSingle(query, repairTrace.toMutableList(), allowCloud = true)
    }

    /**
     * Answers each half and joins them, or returns null to let the caller fall
     * back to the whole query.
     *
     * Null on anything less than two answered halves is the safety property:
     * one answered half plus one abstention is precisely what the app already
     * produced for these questions, so the unsplit path reproduces today's
     * behaviour exactly and the split can only add.
     *
     * The cloud fallback is off for every half after the first. A fragment
     * such as "what happens if I miss it", handed to a general-knowledge model
     * without the sentence that gave "it" a referent, is the confident-and-
     * wrong shape this codebase keeps paying to remove.
     */
    private fun answerCompound(parts: List<String>): AnswerResult? {
        val answered = ArrayList<AnswerResult>()
        val trace = mutableListOf<Pair<String, String>>()
        trace += "compound" to "${parts.size} questions: " + parts.joinToString(" | ")
        parts.forEachIndexed { i, part ->
            val effective = if (i == 0) part else CompoundQuestion.carryOver(part, parts[0])
            val sub = mutableListOf<Pair<String, String>>()
            val r = runCatching {
                answerSingle(effective, sub, allowCloud = i == 0)
            }.getOrNull()
            // Prefixed so two halves cannot both write a "route" row into one
            // flat trace list, which the trace renderer is not ours to change.
            sub.forEach { (k, v) -> trace += "q${i + 1}.$k" to v }
            if (r != null && !r.abstained) answered += r
        }
        if (answered.size < 2) return null

        val leads = answered.map { it.answer.trim() }.distinct()
        if (leads.size < 2) return null
        // A bare "route" row at the top, because the trace panel is not ours
        // to change and every other answer in the app writes one.
        trace.add(0, "route" to
            "${answered.first().route} (compound: ${answered.size} of ${parts.size} halves answered)")
        return AnswerResult(
            answered.first().route,
            leads.joinToString("\n\n"),
            answered.flatMap { it.passages }.distinct(),
            answered.flatMap { it.sources }.distinct(),
            trace,
            abstained = false,
        )
    }

    private fun answerSingle(
        query: String,
        trace: MutableList<Pair<String, String>>,
        allowCloud: Boolean,
    ): AnswerResult {
        val (route, reason) = classify(query)
        trace += "route" to "$route ($reason)"

        // A question can be well-formed, correctly routed, and still have no
        // true answer, because its premise is false. "How many students got an
        // A+ grade" is one: there is no A+ on this scale. Checked here rather
        // than inside a route so it covers all four, and after classification
        // so the route label stays honest about where the question was headed.
        //
        // Reported as an answer, not an abstention, on purpose. Abstaining
        // would hand it to the cloud fallback, which would cheerfully describe
        // some other institution's A+ scale as though it were this one's.
        records.premise(query)?.let { correction ->
            trace += "premise_check" to "grade named in the question is not on this scale"
            trace += "generation" to "deterministic (grade scale from Grades.kt)"
            return AnswerResult(route, correction, emptyList(), emptyList(), trace, abstained = false)
        }

        return when (route) {
            Route.TABULAR -> answerTabular(query, trace, allowCloud)
            Route.GLOBAL -> answerVector(
                query, Route.GLOBAL, HybridSearch.GLOBAL_FANOUT_K, trace, allowCloud, dedupeByDoc = true
            )
            Route.LOCAL -> answerLocal(query, trace, allowCloud)
            Route.FACT -> answerVector(query, Route.FACT, HybridSearch.FACT_TOP_K, trace, allowCloud)
        }
    }

    // --- stage 1 + 2: classification -------------------------------------

    fun classify(query: String): Pair<Route, String> {
        // Stage 1: deterministic rules, owned by whatever reads the tables. For
        // the college that is RouteRules, unit-testable without a database.
        records.route(query)?.let { return it }

        // Stage 2 replaces the Ollama classify call with cosine against three
        // pre-computed route prototypes. Requires the query embedder; without
        // it everything unmatched is FACT, which is what the backend does when
        // the LLM call raises.
        prototypes?.classify(query)?.let { (r, detail) -> return r to "prototype: $detail" }
        return Route.FACT to "default"
    }

    // --- stage 3: per-route retrieval ------------------------------------

    private fun answerVector(
        query: String,
        route: Route,
        topK: Int,
        trace: MutableList<Pair<String, String>>,
        allowCloud: Boolean,
        dedupeByDoc: Boolean = false,
    ): AnswerResult {
        val res = hybrid.search(query, topK)
        if (res.usedLikeFallback) trace += "fts" to "UNAVAILABLE - LIKE fallback in use"
        else trace += "fts" to "${res.ftsHits} hits"
        trace += "vector" to if (res.vecHits > 0) "${res.vecHits} hits" else "unavailable (fts-only)"

        var chunks = res.chunks
        if (dedupeByDoc) {
            // A 30-chunk fan-out over one long document is not a corpus-wide
            // answer, which is the whole point of the GLOBAL route.
            chunks = chunks.distinctBy { it.docId }
            trace += "global_mode" to "chunks (deduped to ${chunks.size} documents)"
        }
        val packed = hybrid.pack(chunks)
        trace += "fused" to "${packed.size} chunks, ${res.bothCount} found by both arms"
        // Named explicitly rather than left to be inferred from the citations:
        // whether an answer leaned on the user's own imports is the first thing
        // to check when an answer looks wrong after an import.
        if (res.userHits > 0) trace += "user_corpus" to "${res.userHits} of your own documents"
        trace += "context" to "${packed.sumOf { it.content.length }} / ${HybridSearch.CONTEXT_BUDGET_CHARS} chars"
        trace += "generation" to "extractive"

        val read = settle(query, res.chunks, packed,
            AnswerComposer.compose(query, packed, vocabulary = vocabulary, topics = pack.topics), trace)
        val composed = read.composed
        trace += "answer_check" to composed.reason
        return withCloudFallback(
            query, route, composed,
            passages = composed.passages.map { it.heading to it.body },
            sources = read.sources,
            trace = trace,
            allowCloud = allowCloud,
        )
    }

    private class Settled(val composed: AnswerComposer.Composed, val sources: List<Source>)

    /**
     * Decides between what the sentence rules found and what [reader] found.
     *
     * A rule that was applied to the question's own number stays: reading a
     * tier table is more than quoting it. Otherwise the reader decides, and the
     * older pick is kept only when the reader finds it about as good as its
     * own. When the reader would rather stay silent, so does the app.
     */
    private fun settle(
        query: String,
        retrieved: List<RetrievedChunk>,
        packed: List<RetrievedChunk>,
        old: AnswerComposer.Composed,
        trace: MutableList<Pair<String, String>>,
    ): Settled {
        val sources = packed.map { Source(it.docId, it.section, it.isUserAdded) }.distinct()
        val reader = reader
        if (reader == null || old.applied) return Settled(old, sources)
        val found = runCatching { reader.read(query, retrieved) }.getOrNull() ?: return Settled(old, sources)
        val sure = "%.2f".format(java.util.Locale.ROOT, found.confidence)
        val best = found.lines.firstOrNull()

        if (!old.abstained) {
            val lead = EvidenceIndex.words(old.lead).joinToString(" ")
            val same = found.ranked.firstOrNull {
                val line = EvidenceIndex.words(it.item.text).joinToString(" ")
                line.contains(lead) || (line.length > 40 && lead.contains(line))
            }?.let { line ->
                // The same fact printed in two notices is one fact.
                val first = found.ranked.first()
                val shared = line.item.textStems.count { it in first.item.textStems }
                if (shared >= 5 && shared * 10 >= 7 * minOf(line.item.textStems.size, first.item.textStems.size)) first else line
            }
            val keep = same != null && reader.acceptable(query, same) && if (best != null) best.score - same.score < KEEP_OLD || (same.check ?: -9.0) >= (best.check ?: 0.0)
            else reader.confidence(same, 0.0).let { c ->
                // Two ways of looking picked the same line first: that counts.
                if (same === found.ranked.first()) c >= EvidenceReader.AGREED
                else c >= EvidenceReader.DOUBTFUL && found.ranked.first().score - same.score < KEEP_OLD
            }
            if (keep && found.lines.size < 2) {
                trace += "reader" to "agrees ($sure)"
                return Settled(old, sources)
            }
        }
        if (best == null || (old.abstained && reader.needsMore(query, found))) {
            trace += "reader" to "not sure enough ($sure)"
            if (old.abstained) return Settled(old, sources)
            return Settled(AnswerComposer.unsure(packed), sources)
        }
        trace += "reader" to "line ${best.item.id} of ${reader.index().items.size} ($sure)"
        val ids = found.lines.map { it.item.chunkId }.distinct()
        val chunks = ids.mapNotNull { id -> packed.firstOrNull { it.id == id } ?: hybrid.chunk(id) }
        val rest = packed.filter { it.id !in ids }
        return Settled(
            AnswerComposer.Composed(
                lead = found.lines.joinToString("\n") { it.item.text },
                passages = (chunks + rest).take(3).map { AnswerComposer.Passage(it.section ?: it.docId, it.content.trim()) },
                abstained = false,
                reason = "reader, ${found.lines.size} of ${found.ranked.size} lines",
            ),
            (chunks + rest).map { Source(it.docId, it.section, it.isUserAdded) }.distinct(),
        )
    }

    // --- cloud fallback ----------------------------------------------------

    /**
     * The one place AnswerComposer's abstention is allowed to be overridden.
     * AnswerComposer itself stays pure and offline -- this is deliberately
     * NOT logic added to it. See its doc comment: abstention there exists
     * because a wrong confident answer about the corpus is the one failure
     * that discredits every correct answer beside it. That reasoning still
     * holds for the corpus. It does not extend to a general-knowledge
     * question the corpus was never going to have an opinion on -- refusing
     * those outright is the failure this whole path exists to fix.
     *
     * - Not an education question at all (the pack's Topics say no): keep
     *   abstaining, but say plainly that it's out of scope rather than
     *   printing the generic "I don't have enough information" sentence.
     * - An education question the corpus missed: try Groq. Success is
     *   labelled as general guidance, never as corpus fact, and is not
     *   flagged as abstained -- it IS an answer, just not from the
     *   student's own records.
     * - Cloud call fails for any reason (no config, no network, rate
     *   limited, timeout, bad response): fall back to the existing
     *   abstention text, unchanged.
     */
    private fun withCloudFallback(
        query: String,
        route: Route,
        composed: AnswerComposer.Composed,
        passages: List<Pair<String, String>>,
        sources: List<Source>,
        trace: MutableList<Pair<String, String>>,
        allowCloud: Boolean,
    ): AnswerResult {
        if (!composed.abstained) {
            return AnswerResult(route, composed.lead, passages, sources, trace, abstained = false)
        }

        // Suppressed for the second half of a compound question. See
        // answerCompound: a fragment whose subject was in the other half is
        // the worst possible thing to hand a general-knowledge model.
        if (!allowCloud) {
            trace += "cloud_fallback" to "suppressed (secondary half of a compound question)"
            return AnswerResult(route, composed.lead, passages, sources, trace, abstained = true)
        }

        if (!pack.topics.inScope(query)) {
            trace += "cloud_fallback" to "skipped (not educational)"
            val lead = pack.topics.offTopicReply
            return AnswerResult(route, lead, passages, sources, trace, abstained = true)
        }

        // Suppressed for the third reason, and the narrowest one: the question
        // names a campus subject, and the college's records hold nothing on it
        // -- see AnswerComposer.Composed.offTopic. There is no grounding to
        // send, and what would come back is a general model's idea of which
        // students at THIS college were caught cheating, which is a claim about
        // the records dressed as an answer.
        //
        // [Topics.namesSubject], not [Topics.inScope], and
        // the difference is the whole scope of this suppression. inScope
        // answers true for anything ambiguous, by design, so using it here
        // would close the cloud path on every general question the corpus does
        // not cover -- which is the path's entire purpose. What is being
        // refused is narrower: "students caught cheating" would be read as a
        // statement about this cohort, and "what is a good laptop" would not.
        //
        // Sources are dropped too. The citation list is built from whatever
        // retrieval ranked highest, and under a reply that says nothing here is
        // relevant, naming three documents contradicts the sentence above them.
        if (composed.offTopic && pack.topics.namesSubject(query)) {
            trace += "cloud_fallback" to "suppressed (corpus holds nothing on this subject)"
            return AnswerResult(route, composed.lead, passages, emptyList(), trace, abstained = true)
        }

        // RAG, not a chatbot: whatever the retrieval pass DID find (even the
        // weak match that made AnswerComposer abstain) goes to the model as
        // grounding context before it is allowed to reach for general
        // knowledge. Empty passages fall back to context = null inside
        // CloudAnswer, which is the pure-general-knowledge path.
        val contextText = passages.joinToString("\n\n") { (heading, body) -> "$heading: $body" }
            .takeIf { it.isNotBlank() }
        val cloudAnswer = cloud?.let { c ->
            runCatching { runBlocking { c.answerWithProvenance(query, contextText) } }.getOrNull()
        }
        val cloudText = cloudAnswer?.text
        if (cloudText != null) {
            trace += "cloud_fallback" to
                (if (cloudAnswer.grounded) "cloud (grounded in corpus, draft + verify pass)"
                 else "cloud (general knowledge, draft + verify pass)")
            // No model name in the user-facing label -- what matters to the
            // student is provenance, not which vendor answered.
            //
            // The two labels are not interchangeable. Retrieval returns its
            // top chunks whether or not they are relevant, so supplying
            // context is not evidence the answer used it: a revaluation
            // question retrieved an unrelated research paper and was answered
            // from general knowledge, while a bonafide question retrieved the
            // right notice and returned that notice's own office, timeline and
            // phone number. Labelling both "not from your college's records"
            // understated the second as badly as the reverse would overstate
            // the first, so the label follows what the model reported doing.
            val lead = cloudText + "\n\n" + if (cloudAnswer.grounded)
                pack.messages.cloudGrounded
            else
                pack.messages.cloudGeneral
            return AnswerResult(route, lead, passages, sources, trace, abstained = false)
        }

        trace += "cloud_fallback" to "unavailable"
        return AnswerResult(route, composed.lead, passages, sources, trace, abstained = true)
    }

    private fun answerLocal(
        query: String,
        trace: MutableList<Pair<String, String>>,
        allowCloud: Boolean,
    ): AnswerResult {
        val linked = graph.linkEntities(query)
        val edges = graph.neighborhood(linked, hops = 2, maxEdges = 40)
        trace += "linked_entities" to if (linked.isEmpty()) "(none)" else linked.joinToString(", ")

        if (edges.isEmpty()) {
            // Entity absent from the graph, or no graph at all. Degrade to
            // vector context rather than answering from nothing. The route
            // label stays LOCAL: relabelling it FACT would inflate route
            // accuracy against a LOCAL-expected question without answering it
            // any better.
            trace += "local_mode" to "graph_miss_vector"
            val res = hybrid.search(query, 3)
            val packed = hybrid.pack(res.chunks)
            trace += "fused" to "${packed.size} chunks"
            trace += "generation" to "extractive"
            val read = settle(query, res.chunks, packed,
                AnswerComposer.compose(query, packed, vocabulary = vocabulary, topics = pack.topics), trace)
            val composed = read.composed
            trace += "answer_check" to composed.reason
            return withCloudFallback(
                query, Route.LOCAL, composed,
                passages = composed.passages.map { it.heading to it.body },
                sources = read.sources,
                trace = trace,
                allowCloud = allowCloud,
            )
        }

        // Hybrid mode: edges and chunks fail in disjoint places. Edges follow
        // the relation; chunks carry the sentence the relation was stated in.
        val edgeText = edges.joinToString("\n")
        val res = hybrid.search(query, HybridSearch.LOCAL_VECTOR_K)
        val packed = hybrid.pack(
            res.chunks,
            maxOf(1000, HybridSearch.CONTEXT_BUDGET_CHARS - edgeText.length)
        )
        trace += "local_mode" to "hybrid (${edges.size} edges + ${packed.size} chunks)"
        trace += "generation" to "extractive"
        val read = settle(query, res.chunks, packed,
            AnswerComposer.compose(query, packed, prefix = edgeText, vocabulary = vocabulary, topics = pack.topics), trace)
        val composed = read.composed
        trace += "answer_check" to composed.reason
        return withCloudFallback(
            query, Route.LOCAL, composed,
            passages = composed.passages.map { it.heading to it.body },
            sources = read.sources,
            trace = trace,
            allowCloud = allowCloud,
        )
    }

    private fun answerTabular(
        query: String,
        trace: MutableList<Pair<String, String>>,
        allowCloud: Boolean,
    ): AnswerResult {
        // The student tables hold exactly one college. Every template below
        // matches on keywords alone, so "how many students failed at IIT
        // Bombay" matched result_count and answered this college's 35 as if it
        // were IIT Bombay's -- confidently, with a TABULAR badge. Refuse before
        // any template runs. Only TABULAR is gated: a FACT question mentioning
        // another institution is legitimately answerable from the papers in
        // the corpus, but a student-record question about one is not.
        pack.scope.foreign(query)?.let { institution ->
            trace += "scope_gate" to "foreign institution: $institution"
            return AnswerResult(
                Route.TABULAR, pack.scope.refusal(institution),
                emptyList(), emptyList(), trace, abstained = true,
            )
        }

        var answer = ""
        try {
            // The records engine writes its own trace: which template or plan
            // ran, the SQL, and anything the question asked that it ignored.
            val r = records.answer(query, trace)
            if (r.refused) {
                return AnswerResult(
                    Route.TABULAR, r.text, emptyList(), emptyList(), trace, abstained = true,
                )
            }
            answer = r.text
        } catch (e: Throwable) {
            // Log the exception type only, never a payload -- these rows are
            // student records.
            trace += "tabular_error" to (e.javaClass.simpleName)
            answer = ""
        }

        if (answer.isBlank()) {
            // TABULAR-miss -> FACT. The single most important line in the
            // router: on the backend stress set this moved FACT accuracy from
            // 50% to 94%. The route is honestly reported as FACT afterwards,
            // because the answer now comes from the vector path.
            trace += "tabular_fallback" to "TABULAR->FACT"
            return answerVector(query, Route.FACT, HybridSearch.FACT_TOP_K, trace, allowCloud)
        }
        trace += "generation" to "deterministic SQL (no model involved)"
        return AnswerResult(Route.TABULAR, answer, emptyList(), emptyList(), trace)
    }

    private companion object {
        /** How much better the reader's line must score to replace the older pick. */
        const val KEEP_OLD = 0.6
    }
}
