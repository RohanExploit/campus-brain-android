package com.campusbrain.app.retrieval

import com.campusbrain.app.data.BrainDb
import com.campusbrain.app.data.DocTitles
import com.campusbrain.app.data.RetrievedChunk
import com.campusbrain.app.data.query
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Finds the one line of the corpus that answers a question, and says how sure
 * it is.
 *
 * Search already brought back the right passage for most questions the app got
 * wrong; what failed was picking the line, because that was done by counting
 * shared words. "I woke up with fever, by what time does my boss need to know"
 * shares none with "Tell your manager before 9:30 in the morning on the first
 * day". The model on the phone knows those two are close, so it is asked about
 * every likely line, word by word, and about the kind of answer wanted.
 *
 * Nothing is generated. What comes back is always a line of a document.
 */
class EvidenceReader(
    private val db: BrainDb,
    private val hybrid: HybridSearch,
    private val embedder: QueryEmbedder,
    /** Reads question and line together. Null means going by the vectors alone. */
    private val checker: AnswerChecker? = null,
) {
    /** [check] is the checker's word on this line, null when it was not asked. */
    class Scored(
        val item: EvidenceIndex.Item,
        val features: DoubleArray,
        val score: Double,
        val check: Double? = null,
        /** How well each content word of the question is met here, and what it weighs. */
        val met: DoubleArray = DoubleArray(0),
        val weight: DoubleArray = DoubleArray(0),
    )

    private var built: Pair<String, EvidenceIndex>? = null

    /** Built on the first question, and again when the user adds a document. */
    @Synchronized
    fun index(): EvidenceIndex {
        val signature = hybrid.userChunkSignature()
        built?.let { (seen, index) -> if (seen == signature) return index }
        val titles = DocTitles(db)
        val own = db.conn.query("SELECT id, doc_id, section, content FROM chunks ORDER BY id") {
            EvidenceIndex.Chunk(it.getLong(0), it.getText(1), if (it.isNull(2)) null else it.getText(2), it.getText(3))
        }
        return EvidenceIndex.build(own + hybrid.userChunks(), titles::label).also { built = signature to it }
    }

    /** Readings of lines asked about before. The same few answer most questions. */
    private val readings = object : LinkedHashMap<String, QueryEmbedder.Reading?>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, QueryEmbedder.Reading?>) = size > 600
    }

    @Synchronized
    private fun reading(text: String) = readings.getOrPut(text) { embedder.read(text) }

    /** Likely lines, best first. Empty when there is nothing to go on. */
    fun rank(question: String, retrieved: List<RetrievedChunk>, limit: Int = CANDIDATES): List<Scored> {
        val index = index()
        val wanted = Wanted.of(question)
        val terms = EvidenceIndex.stems(question).distinct()
        if (terms.isEmpty() || index.items.isEmpty()) return emptyList()
        val weights = terms.associateWith { index.weight(it) }
        val total = weights.values.sum()
        val q = embedder.read(question) ?: return emptyList()
        val near = hybrid.chunkSimilarity(q.pooled)
        val rankOf = HashMap<Long, Int>()
        retrieved.forEachIndexed { i, c -> rankOf.putIfAbsent(c.id, i) }

        fun lexical(item: EvidenceIndex.Item, textOnly: Boolean): Double = terms.sumOf { t ->
            if (t in item.textStems || (!textOnly && t in item.headingStems)) weights.getValue(t) else 0.0
        } / total

        /** [lexical] over everything, taking a word for its synonym. */
        fun meaning(item: EvidenceIndex.Item): Double = terms.sumOf { t ->
            val near = EvidenceIndex.synonymsOf(t)
            when {
                t in item.textStems || t in item.headingStems -> weights.getValue(t)
                near.any { it in item.textStems || it in item.headingStems } -> 0.8 * weights.getValue(t)
                else -> 0.0
            }
        } / total
        val strangers = terms.count { t ->
            !index.knows(t) && t.none(Char::isDigit) && EvidenceIndex.synonymsOf(t).isEmpty()
        }.toDouble() / terms.size
        val names = EvidenceIndex.words(question).count { w ->
            w.none(Char::isDigit) && w.length > 2 && w !in QuestionRepair.english.common && !index.knows(EvidenceIndex.stem(w))
        }

        // A cheap first look at every line decides which ones the model reads.
        val shortlist = index.items.map { item ->
            val rank = rankOf[item.chunkId]
            val cheap = 0.7 * lexical(item, false) + 0.5 * meaning(item) + 0.4 * lexical(item, true) + 1.2 * (near[item.chunkId] ?: 0.0) +
                (if (rank != null) 0.35 / (1 + rank * 0.3) else 0.0) + 0.1 * wanted.fit(item.text)
            item to cheap
        }.sortedByDescending { it.second }.take(limit)

        val asked = q.words.indices.filter { i ->
            val w = q.words[i]
            w.any(Char::isLetterOrDigit) && !EvidenceIndex.isEmptyWord(w)
        }
        val askedWeight = asked.map { index.weight(EvidenceIndex.stem(q.words[it])) }
        val figures = FIGURE.findAll(question).map { it.value.lowercase() }.toSet()

        return shortlist.map { (item, _) ->
            val r = reading(item.context + ". " + item.text)
            val headingWords = EvidenceIndex.words(item.context).size
            var soft = 0.0; var softText = 0.0; var least = 1.0
            var textVector = FloatArray(0)
            val met = DoubleArray(asked.size)
            if (r != null) {
                val split = min(splitAt(r.words, headingWords), r.words.size)
                textVector = FloatArray(q.pooled.size)
                for (j in split until r.words.size) for (k in textVector.indices) textVector[k] += r.vectors[j][k]
                normalize(textVector)
                val sum = askedWeight.sum().coerceAtLeast(1e-6)
                asked.forEachIndexed { n, i ->
                    var best = 0.0; var bestText = 0.0
                    for (j in r.words.indices) {
                        if (!r.words[j].any(Char::isLetterOrDigit)) continue
                        val s = dot(q.vectors[i], r.vectors[j])
                        if (s > best) best = s
                        if (j >= split && s > bestText) bestText = s
                    }
                    soft += best * askedWeight[n] / sum
                    softText += bestText * askedWeight[n] / sum
                    if (askedWeight[n] > 0.3) least = min(least, best)
                    met[n] = best
                }
            }
            val whole = (item.context + " " + item.text).lowercase()
            val features = doubleArrayOf(
                1.0,
                if (r != null) dot(q.pooled, r.pooled) else 0.0,
                if (r != null) dot(q.pooled, textVector) else 0.0,
                near[item.chunkId] ?: 0.0,
                soft, softText, least,
                lexical(item, false), lexical(item, true),
                if (wanted.fit(item.text) > 0) 1.0 else 0.0,
                if (wanted.fit(item.text) < 0) 1.0 else 0.0,
                if (item.isRow) 1.0 else 0.0,
                ln(item.text.length.toDouble()) / 6,
                rankOf[item.chunkId]?.let { 1.0 / (1 + it) } ?: 0.0,
                if (figures.isEmpty()) 0.0 else figures.count { !contains(whole, it) }.toDouble() / figures.size,
                meaning(item), strangers, min(names, 2).toDouble(),
            )
            Scored(item, features, features.indices.sumOf { features[it] * WEIGHTS[it] }, null, met, askedWeight.toDoubleArray())
        }.sortedByDescending { it.score }.let { check(question, it) }
    }

    /** The vectors choose who is heard; the checker decides between them. */
    private fun check(question: String, ranked: List<Scored>): List<Scored> {
        val heard = ranked.take(CHECKED)
        val scores = checker?.score(question, heard.map { it.item.context + ". " + it.item.text }) ?: return ranked
        val top = heard.first().score
        return heard.mapIndexed { i, s ->
            val word = scores[i].toDouble()
            Scored(s.item, s.features, word + VECTOR_SHARE * (s.score - top), word, s.met, s.weight)
        }.sortedByDescending { it.score }
    }

    /** What the reader concluded. [lines] is empty when it would rather not say. */
    class Finding(val lines: List<Scored>, val nearest: Scored?, val confidence: Double, val ranked: List<Scored>)

    fun read(question: String, retrieved: List<RetrievedChunk>): Finding {
        val ranked = rank(question, retrieved)
        if (aboutOthers(question)) return Finding(emptyList(), null, 0.0, emptyList())
        val best = pick(question, ranked)
        val parts = parts(question).takeIf { it.size > 1 } ?: choices(question) ?: listOf(question)
        val compares = COMPARES.containsMatchIn(question)
        val lines = ArrayList<Scored>()
        var sure = best?.second ?: 0.0
        if (best != null && sure >= SURE) lines += best.first

        if (parts.size > 1) {
            // Each half is asked by itself, leaning toward the document that
            // answered the other one.
            for (part in parts) {
                val leader = lines.firstOrNull()?.item ?: best?.first?.item
                val asked = standalone(part, parts)
                val found = pick(part, rank(asked, retrieved).map { s ->
                    val near = when {
                        leader == null -> 0.0
                        s.item.chunkId == leader.chunkId -> 0.8
                        s.item.docId == leader.docId -> 0.4
                        else -> 0.0
                    }
                    Scored(s.item, s.features, s.score + near, s.check, s.met, s.weight)
                }.sortedByDescending { it.score }) ?: continue
                if (found.second < SURE - PART_SLACK) continue
                sure = max(sure, found.second)
                if (lines.none { same(it, found.first) }) lines += found.first
            }
        }
        if (lines.isEmpty()) return Finding(emptyList(), ranked.firstOrNull(), sure, ranked)

        if (parts.size > 1 || compares) {
            missing(lines, ranked)?.let { lines += it }
        } else {
            ranked.firstOrNull { !same(it, lines[0]) && it.item.chunkId == lines[0].item.chunkId }
                ?.takeIf { lines[0].score - it.score < CLOSE && acceptable(question, it) }
                ?.let { lines += it }
        }
        return Finding(lines.take(MAX_LINES), ranked.firstOrNull(), sure, ranked)
    }

    /**
     * "How many days can Infosys employees work from home": the name before
     * the people or the place is nowhere in the documents, so what they say
     * about their own people is no answer.
     */
    private fun aboutOthers(question: String): Boolean {
        val index = index()
        val words = EvidenceIndex.words(question)
        fun stranger(w: String) = w.length > 2 && w.none(Char::isDigit) && !EvidenceIndex.isEmptyWord(w) &&
            w !in QuestionRepair.english.common && !index.knows(EvidenceIndex.stem(w)) && EvidenceIndex.synonymsOf(EvidenceIndex.stem(w)).isEmpty()
        return words.indices.any { i ->
            OTHERS.matches(words[i]) && (stranger(words.getOrElse(i - 1) { "" }) || (i > 1 && stranger(words[i - 2]) && !EvidenceIndex.isEmptyWord(words[i - 1])))
        }
    }

    /**
     * The line, near the ones already chosen, that meets what they leave unmet.
     * "Computer or mechanical, which costs more" needs both rows of the table.
     */
    private fun missing(lines: List<Scored>, ranked: List<Scored>): Scored? {
        val known = ranked.filter { r -> lines.any { it.item.id == r.item.id } }
        if (known.isEmpty()) return null
        val docs = lines.map { it.item.docId }.toSet()
        fun gain(s: Scored) = s.met.indices.sumOf { i -> s.weight[i] * max(0.0, s.met[i] - known.maxOf { it.met[i] }) } /
            s.weight.sum().coerceAtLeast(1e-6)
        return ranked.filter { r -> r.item.docId in docs && lines.none { same(it, r) } }
            .maxByOrNull { gain(it) + 0.02 * it.score }?.takeIf { gain(it) >= NEW_GROUND }
    }

    /** A half that lost its subject in the cut gets the other half's words. */
    private fun standalone(part: String, parts: List<String>): String {
        val own = EvidenceIndex.stems(part)
        if (own.size >= 3 && !PRONOUN.containsMatchIn(part)) return part
        val rest = parts.filter { it != part }.flatMap { EvidenceIndex.words(it) }
            .filter { !EvidenceIndex.isEmptyWord(it) && EvidenceIndex.stem(it) !in own }
        return (part + " " + rest.joinToString(" ")).trim()
    }

    private fun same(a: Scored, b: Scored): Boolean =
        a.item.id == b.item.id || a.item.text.contains(b.item.text) || b.item.text.contains(a.item.text)

    /** The best line that could be an answer of the kind asked for. */
    private fun pick(question: String, ranked: List<Scored>): Pair<Scored, Double>? {
        val at = ranked.indexOfFirst { acceptable(question, it) }
        if (at < 0) return null
        val margin = ranked[at].score - (ranked.getOrNull(at + 1)?.score ?: 0.0)
        val sure = confidence(ranked[at], margin)
        return ranked[at] to if (elsewhere(question, ranked[at].item)) sure * ELSEWHERE else sure
    }

    /** A price without money in it, or a reason without a because, is no answer. */
    fun acceptable(question: String, s: Scored): Boolean {
        val wanted = Wanted.of(question)
        if (wanted.strict && wanted.fit(s.item.text) <= 0) return false
        return !contradicts(question, s.item)
    }

    /**
     * "Semester 7" is not answered by a line about semester 5. Only a different
     * number under the same name counts: a line that says nothing about
     * semesters may still be the answer.
     */
    private fun contradicts(question: String, item: EvidenceIndex.Item): Boolean {
        val asked = numbered(question)
        if (asked.isEmpty()) return false
        val said = numbered(item.context + " " + item.text)
        return asked.any { (what, which) -> said[what]?.let { found -> found.none { it in which } } ?: false }
    }

    /** "The warden of Block C", and the line names no block. */
    private fun elsewhere(question: String, item: EvidenceIndex.Item): Boolean {
        val said = (item.context + " " + item.text).lowercase()
        return PLACE.findAll(question.lowercase()).any { !Regex("\\b" + Regex.escape(it.groupValues[1]) + "s?\\b").containsMatchIn(said) }
    }

    /**
     * Where the older rules saw no answer, two kinds of question need more than
     * one likely line: one with a word that is in no document, and one that
     * asks for two things to be compared.
     */
    fun needsMore(question: String, found: Finding): Boolean =
        (found.confidence < SURE_ALONE && hasUnheardWord(question)) || (found.lines.size < 2 && COMPARE.containsMatchIn(question))

    /** "How do I apply for revaluation", where no document says revaluation. */
    private fun hasUnheardWord(question: String): Boolean = EvidenceIndex.words(question).any {
        it.length > 5 && it.none(Char::isDigit) && !EvidenceIndex.isEmptyWord(it) && !index().knows(EvidenceIndex.stem(it)) &&
            EvidenceIndex.synonymsOf(EvidenceIndex.stem(it)).isEmpty()
    }

    private fun numbered(text: String): Map<String, Set<String>> {
        val out = HashMap<String, HashSet<String>>()
        for (m in NUMBERED.findAll(text.lowercase())) {
            val what = m.groupValues[1].ifEmpty { m.groupValues[4] }.take(3).replace("int", "ass")
            val which = m.groupValues[2].ifEmpty { m.groupValues[3] }
            out.getOrPut(what) { HashSet() }.add(ROMAN[which] ?: which)
        }
        return out
    }

    fun confidence(s: Scored, margin: Double): Double {
        if (s.check != null) return 1 / (1 + Math.exp(-s.check))
        val f = s.features
        val x = -0.705 + 0.172 * s.score + 0.249 * margin - 3.432 * f[4] + 1.284 * f[6] + 0.513 * f[15] -
            1.698 * f[14] - 0.271 * f[10] - 0.298 * f[16] + 0.238 * f[17] + 1.693 * f[1]
        return 1 / (1 + Math.exp(-x))
    }

    /** "How long is it, and what does it cost" is two questions. */
    private fun parts(question: String): List<String> {
        val cut = question.split(SPLIT).map { it.trim() }.filter { EvidenceIndex.stems(it).isNotEmpty() && it.split(' ').size >= 3 }
        return if (cut.size in 2..3) cut else listOf(question)
    }

    /** "Which is longer, Dhara or Megha" is asked once about each. */
    private fun choices(question: String): List<String>? {
        val m = CHOICE.find(question) ?: return null
        val (a, b) = m.destructured
        val index = index()
        if (listOf(a, b).any { !index.knows(EvidenceIndex.stem(it.lowercase())) || EvidenceIndex.isEmptyWord(it.lowercase()) }) return null
        if (!COMPARES.containsMatchIn(question)) return null
        return listOf(question.replaceRange(m.range, a), question.replaceRange(m.range, b))
    }

    /** Where the heading stops in the tokenizer's own words. */
    private fun splitAt(words: List<String>, headingWords: Int): Int {
        var seen = 0
        words.forEachIndexed { i, w ->
            if (seen >= headingWords && w == ".") return i + 1
            if (w.any(Char::isLetterOrDigit)) seen++
        }
        return 0
    }

    private fun contains(text: String, figure: String): Boolean =
        Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(figure) + "(?![\\p{L}\\p{N}])").containsMatchIn(text)

    private fun dot(a: FloatArray, b: FloatArray): Double {
        var s = 0f
        for (i in 0 until min(a.size, b.size)) s += a[i] * b[i]
        return s.toDouble()
    }

    private fun normalize(v: FloatArray) {
        var s = 0f
        for (x in v) s += x * x
        val n = max(Math.sqrt(s.toDouble()), 1e-9).toFloat()
        for (i in v.indices) v[i] /= n
    }

    /** The kind of thing a right answer has to contain. */
    internal enum class Wanted(private val shape: Regex?, val strict: Boolean = false) {
        /** "Last date for the fee" wants a day on the calendar, or how long there is. */
        DEADLINE(Regex("""\b\d{1,2}(?:st|nd|rd|th)?\s+(?:of\s+)?(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)|\b(?:january|february|march|april|june|july|august|september|october|november|december)\s+\d|\b(?:mon|tues|wednes|thurs|fri|satur|sun)day|\b\d{1,2}[/-]\d{1,2}[/-]\d{2,4}\b|\b(?:within|before|by)\b.*\d|\b(?:first|last|\d+(?:st|nd|rd|th))\s+(?:working\s+)?day\b""", RegexOption.IGNORE_CASE), strict = true),
        DATE(Regex("""\b\d{1,2}\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)|\b(?:january|february|march|april|june|july|august|september|october|november|december)\b|\b(?:mon|tues|wednes|thurs|fri|satur|sun)day|\b\d{1,2}[:.]\d{2}\b|\bwithin\b|\bbefore\b|\bafter\b|\b(?:first|last|working|same|next)\s+(?:working\s+)?days?\b|\bevery\b""", RegexOption.IGNORE_CASE)),
        TIME(Regex("""\b\d{1,2}[:.]\d{2}\b|\b\d{1,2}\s*(?:am|pm)\b|\bnoon\b|\bmidnight\b""", RegexOption.IGNORE_CASE), strict = true),
        MONEY(Regex("""(?:\brs\b\.?|₹|\binr\b|\brupees?\b)\s*\d|\d\s*(?:rupees|lpa|%|percent)|\bfree\b|\bno (?:\w+ )?(?:fee|charge|cost)""", RegexOption.IGNORE_CASE), strict = true),
        DURATION(Regex("""(?:\d|\bone|\btwo|\bthree|\bfour|\bfive|\bsix|\bseven|\beight|\bnine|\bten|\btwelve)\s*(?:working |calendar |full )?(?:minute|hour|day|week|month|year)|\bmonthly\b|\bweekly\b|\bdaily\b|\d{4}\s+to\s+\d""", RegexOption.IGNORE_CASE)),
        NUMBER(Regex("""\d|\b(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|half|twice|no)\b""", RegexOption.IGNORE_CASE)),
        PERSON(Regex("""\b(?:mr|mrs|ms|dr|prof|shri|smt)\b|\b[A-Z][a-z]+\s+[A-Z][a-z]+|\b(?:manager|officer|head|warden|team|committee|technician|supervisor|department|office|desk|staff|employee|principal|coordinator)s?\b""")),
        PHONE(Regex("""\+?\d[\d -]{5,}|\bextension\b|\bext\b|@|\b(?:call|dial|ring)\b.*\d{3}""", RegexOption.IGNORE_CASE), strict = true),
        REASON(Regex("""\bbecause\b|\bdue to\b|\bsince\b|\bso that\b|\breason|\btherefore\b|\bin order to\b|\botherwise\b|\bto (?:avoid|prevent|protect|keep|ensure)\b|\bas (?:it|they|the)\b""", RegexOption.IGNORE_CASE), strict = true),
        ANY(null);

        /** 1 when it is there, -1 when it is missing, 0 when nothing special is wanted. */
        fun fit(text: String): Int = when {
            shape == null -> 0
            // In a row, "Distributed Systems" has the shape of a name too.
            this == PERSON && ROW.containsMatchIn(text) -> if (NAMED.containsMatchIn(text)) 1 else -1
            shape.containsMatchIn(text) -> 1
            else -> -1
        }

        companion object {
            private val ROW = Regex("""^[^:;.]{2,40}: [^;]+; """)
            private val NAMED = Regex("""\b(?:Mr|Mrs|Ms|Dr|Prof|Shri|Smt)\b|\b(?:Faculty|Teacher|Contact|SPOC|Officer|Coordinator|Head|Warden|Manager|Owner|Chair\w*|Convenor|Name|Person|Lead|Trainer|Incharge|In-charge)\b[^:;]*:""")
            private val CUES = listOf(
                REASON to Regex("""^\s*(?:\w+\s+){0,2}why\b(?! not)"""),
                PHONE to Regex("""\b(?:phone|mobile|helpline|contact) (?:no|num|number)|\bhelpline\b|\bnumber (?:do i|to) (?:call|dial|ring)|\bextension\b|\bemail\b"""),
                TIME to Regex("""\bwhat time\b|\bby what time\b|\btimings?\b|\bopening hours\b|\bo'?clock\b|\btill what time\b"""),
                DEADLINE to Regex("""\blast (?:date|day)\b|\bdeadline\b|\bdue date\b|\bby when\b|\btill when\b|\bon what date\b|\b(?:is|on) what date\b|\bwhat (?:is the )?date\b|\bwhich date\b"""),
                DURATION to Regex("""\bhow (?:long|soon|quick(?:ly)?|early|often)\b|\bhow many (?:\w+ )?(?:minutes|hours|days|weeks|months|years)\b|\b(?:period|duration)\b"""),
                MONEY to Regex("""\bhow much\b.*\b(?:cost|pay|fee|fees|fine|charge|money|price|rent|deposit|salary)\b"""),
                DATE to Regex("""\bwhen\b|\bwhat date\b|\bwhich (?:date|day)\b|\blast date\b|\bdeadline\b|\bdue date\b|\bfrom what date\b|\bby when\b|\btill when\b"""),
                MONEY to Regex("""\b(?:cost|fee|fees|fine|charges?|price|rent|deposit|stipend|rate|amount)\b"""),
                NUMBER to Regex("""\bhow (?:many|much|big|far|fast|old|tall|heavy)\b|\bpercentage\b|\bpercent\b|\bminimum\b|\bmaximum\b|\blimit\b|\bcutoff\b|\bat least\b"""),
                PERSON to Regex("""\bwho(?:se|m)?\b|\bfaculty\b.*\bname\b|\bname of\b.*\b(?:faculty|teacher|warden|manager|head)\b|\bwhose\b"""),
            )

            fun of(question: String): Wanted {
                val q = question.lowercase()
                return CUES.firstOrNull { it.second.containsMatchIn(q) }?.first ?: ANY
            }
        }
    }

    companion object {
        const val CANDIDATES = 36
        private const val MAX_LINES = 3

        private val NUMBERED = Regex(
            """\b(sem(?:ester)?|year|assessment|internal|block|phase|class|floor)[\s-]*(\d{1,2}|i{1,3}|iv|vi{0,3}|[a-d])\b|\b(\d{1,2})(?:st|nd|rd|th)[\s-]+(sem(?:ester)?|year|class|floor)\b"""
        )
        private val PLACE = Regex("""\b(block|wing|tower|branch|gate|platform)\s+(?:no\.?\s*)?(?:\d{1,2}|[a-h])\b""")
        private const val ELSEWHERE = 0.7
        private val ROMAN = mapOf("i" to "1", "ii" to "2", "iii" to "3", "iv" to "4", "v" to "5", "vi" to "6", "vii" to "7", "viii" to "8")
        private const val PART_SLACK = 0.1

        /** Share of the question a further line must newly meet to be shown. */
        private const val NEW_GROUND = 0.05
        private val COMPARES = Regex(
            """\b(?:compared?|versus|vs|both|each|difference|than)\b|\b\w+er\b.*\bor\b|\bwhich\b.*\bor\b""", RegexOption.IGNORE_CASE
        )
        private val COMPARE = Regex("""\bcompare\b|\bcomparison\b|\bdifference between\b""", RegexOption.IGNORE_CASE)
        private val PRONOUN = Regex("""\b(?:it|that|they|them|this|those|there|one|its)\b""", RegexOption.IGNORE_CASE)

        /** Lines the checker reads for one question. */
        const val CHECKED = 14
        private const val VECTOR_SHARE = 1.0
        private val SPLIT = Regex("""[?;]\s+|,\s*(?:and\s+)?|\s+and\s+|\s+-\s+|[.!]\s+""", RegexOption.IGNORE_CASE)
        private val CHOICE = Regex("""\b(\p{L}{3,})\s+(?:or|vs\.?|versus)\s+(\p{L}{3,})\b""", RegexOption.IGNORE_CASE)
        private val OTHERS = Regex(
            """\b(?:employees?|staff|workers?|students?|customers?|college|university|institute|company|ltd|limited|school|hospital|bank)\b""", RegexOption.IGNORE_CASE
        )
        private val FIGURE = Regex("""(?<![\p{L}\p{N}])(?=\p{Alnum}*\d)\p{Alnum}+""")

        /** How likely the best line has to be before it is stated as the answer. */
        const val SURE = 0.50

        /** Below this even a line the older rules picked is not stated. */
        const val DOUBTFUL = 0.30

        /** Enough for a line that both the older rules and the reader put first. */
        const val AGREED = 0.09

        /** What it takes to answer where the older rules saw nothing. */
        const val SURE_ALONE = 0.65

        /** A second line this close to the first is shown with it. */
        private const val CLOSE = 0.35

        /**
         * Fitted, not guessed: 600 questions of the public SQuAD training set
         * and the practice half of our own questions. Order as in [rank].
         */
        internal val WEIGHTS = doubleArrayOf(
            0.0, 3.04, 3.48, 2.23, 2.99, 2.80, 2.03, 0.60, 0.17, 0.83, -0.83, -0.25, -1.37, 1.42, -1.57, 3.30, 0.0, 0.0
        )
    }
}
