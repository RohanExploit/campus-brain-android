package com.campusbrain.app.answer

import com.campusbrain.app.pack.OrgPack

/**
 * Decides whether a question is in scope for a "college and campus life"
 * answer, before the router is allowed to fall back to the cloud.
 *
 * The bias here is deliberate and asymmetric, the mirror image of the one in
 * AnswerComposer: there, a wrong confident answer is the expensive failure,
 * so the bar for staying silent is low. Here, the expensive failure runs the
 * other way. A false "educational" costs one useless general-knowledge
 * answer from Groq about the weather -- mildly embarrassing, cheap to shrug
 * off. A false "not educational" refuses a legitimate student mid-demo with
 * "that's not what I do", which is the one failure mode this whole change
 * exists to eliminate. So the vocabulary below is kept wide, matched by
 * loose substring/stem rather than exact word boundaries, and an ambiguous
 * or unmatched query defaults to educational rather than to abstention.
 *
 * This is the college's gate. The rule itself is [Topics], and the words are in
 * the college pack.
 */
object TopicGate {
    private val topics: Topics get() = OrgPack.college.topics

    fun isEducational(query: String): Boolean = topics.inScope(query)
    fun namesCampusSubject(query: String): Boolean = topics.namesSubject(query)
    fun isDomainVocabulary(term: String): Boolean = topics.isDomainVocabulary(term)
}

/**
 * An organization's everyday words, from its pack.
 *
 * [terms] are loose stems on purpose: "librar" catches library/librarian,
 * "attend" catches attendance/attending, "reval" catches revaluation. A stray
 * extra match (e.g. "intern" inside "international") only ever pushes a query
 * toward the cheap failure mode described on [TopicGate].
 *
 * [offTopic] is small and explicit. It only wins when nothing in [terms]
 * matched -- see [inScope].
 */
class Topics(
    private val terms: List<String>,
    private val offTopic: List<String>,
    /** What to say to a question that is plainly about something else. */
    val offTopicReply: String,
    /**
     * How much of a question one passage has to cover before a sentence of it
     * may be the answer: the share of the question's words that the passage or
     * its heading contains, counting only words the corpus knows. 0 is off.
     *
     * Asked "what is the salary of Tejas Vaghmode", the company corpus has a
     * sentence with both his names in it, about complaints. It says nothing
     * about a salary, and neither does its passage, so 0.75 refuses it. The
     * college leaves this off: its answers were measured without it.
     */
    val minCoverage: Double = 0.0,
) {

    /**
     * True unless the query clearly matches only the non-educational list
     * and nothing in the educational one. See the class doc for why the
     * asymmetry is intentional.
     */
    fun inScope(query: String): Boolean {
        if (namesSubject(query)) return true
        val q = query.lowercase()
        val nonEducational = offTopic.any { q.contains(it) }
        return !nonEducational
    }

    /**
     * Does the query actually SAY something about campus, as opposed to merely
     * not saying anything against it?
     *
     * The first line of [inScope], separated out because the difference
     * between the two matters to one caller. [inScope] answers true for
     * "what is the capital of France" -- nothing matched either list and the
     * documented bias resolves ambiguity toward answering. That is the right
     * default for deciding whether to try the cloud. It is the wrong test for
     * deciding whether a wrong answer would be a claim about this college, and
     * that is what this one is for.
     */
    fun namesSubject(query: String): Boolean {
        val q = query.lowercase()
        return terms.any { q.contains(it) }
    }

    /**
     * Is [term] one of the domain words that identifies nothing in particular?
     *
     * Same list, read the other way round. [inScope] asks whether a whole
     * query is about college at all; this asks whether ONE word carries any
     * information about which college question is being asked. "student",
     * "subject" and "exam" do not -- they are in most of the 493 chunks and in
     * most of the questions -- while "cheating" and "condonation" do.
     *
     * [AnswerCheck] needs that distinction because its topic-overlap floor
     * counts every content word as equal evidence, and two generic words are
     * enough to make an unrelated passage look like an answer. Reusing this
     * list rather than writing a second one is deliberate: a divergence between
     * "words the gate treats as campus vocabulary" and "words the answer check
     * treats as uninformative" would be invisible until it mis-answered.
     *
     * Matched by prefix in both directions so a stem catches its inflections
     * ("attendance" against "attend") and a plural catches its stem ("exams",
     * already reduced to "exam", against "exam"). Entries shorter than three
     * characters are skipped -- they would match half the vocabulary.
     */
    fun isDomainVocabulary(term: String): Boolean {
        val t = term.lowercase()
        return terms.asSequence()
            .map { it.trim() }
            .filter { it.length >= 3 }
            .any { t.startsWith(it) || it.startsWith(t) }
    }
}
