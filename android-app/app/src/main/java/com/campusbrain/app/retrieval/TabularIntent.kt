package com.campusbrain.app.retrieval

import com.campusbrain.app.Grades

/**
 * Port of retrieval/intent.py -- the cascade that runs when no deterministic
 * template matched. Same six kinds, same order, same veto lists.
 */
object TabularIntent {

    data class Intent(val kind: String, val params: Map<String, String> = emptyMap())

    /**
     * Words meaning "one student's record". `cgpa`/`sgpa`/`gpa` are here because
     * "What is the CGPA of <person>?" is a single-student lookup that carries
     * none of the other keywords.
     */
    private val LOOKUP_KW = listOf(
        "result", "results", "record", "marksheet", "marks", "grade",
        "grades", "score", "scores", "details", "cgpa", "sgpa", "gpa",
    )

    /**
     * Aggregate markers that veto the single-student reading. Without this,
     * threshold questions ("students below 6 SGPA", "how many scored above 8")
     * would be treated as somebody's name.
     */
    private val AGG_KW = listOf(
        "how many", "count", "number of", "list", "which", "average",
        "percentage", "rate", "top ", "most", " all ", "every", "each",
        "below", "under", "above", "greater", "or more", "at least",
        "atleast", "highest", "lowest", "bottom", "topper", "rank",
    )

    private val ROLL = Regex("(\\d{10,15})")
    private val BELOW_THRESHOLD = Regex("(?:below|under|sgpa)\\D{0,10}(\\d+(?:\\.\\d+)?)")
    private val ANY_DECIMAL = Regex("(\\d+\\.\\d+)")

    fun classify(query: String): Intent {
        val q = query.lowercase()

        if (q.contains("search for") || q.contains("list all") ||
            q.contains("which students") || q.contains("at least") || q.contains("atleast")
        ) {
            val simpleNameSearch = q.contains("search for") &&
                !(q.contains("fail") || q.contains("sgpa") || q.contains("subject") ||
                    q.contains("grade") || q.contains("sem"))
            return if (simpleNameSearch) Intent("name_search") else Intent("dynamic_sql")
        }

        // A personal-name query asking for a result/record/marksheet, in any
        // word order. Must use fuzzy name search, never an equality match: the
        // DB stores "SURNAME NAME MIDDLE" upper-cased.
        if (LOOKUP_KW.any { q.contains(it) } && AGG_KW.none { q.contains(it) }) {
            val roll = ROLL.find(query)?.groupValues?.get(1)
            return if (roll != null) Intent("record_by_roll", mapOf("roll" to roll))
            else Intent("name_search")
        }

        if (q.contains("average sgpa")) return Intent("average_sgpa")

        if (q.contains("fail")) {
            return if (q.contains("how many") || q.contains("count") || q.contains("number")) {
                Intent("count_failures")
            } else Intent("dynamic_sql")
        }

        if (q.contains("below") && q.contains("sgpa")) {
            // Anchor the threshold to its keyword: "semester 3 students below
            // 6 sgpa" must give 6, not 3.
            val t = BELOW_THRESHOLD.find(q)?.groupValues?.get(1)
                ?: ANY_DECIMAL.find(query)?.groupValues?.get(1)
            return Intent("below_sgpa", mapOf("threshold" to (t ?: "6.0")))
        }

        if (q.contains("record") || q.contains("roll") || q.contains("student") || q.contains("score")) {
            val roll = ROLL.find(query)?.groupValues?.get(1)
            return if (roll != null) Intent("record_by_roll", mapOf("roll" to roll))
            else Intent("name_search")
        }

        return Intent("dynamic_sql")
    }
}

/**
 * A question about the results tables, read as conditions plus a figure.
 *
 * [SqlTemplates] matches whole questions by keyword, so a wording it has never
 * met gets the nearest figure rather than its own: "at least 7 but less than 8"
 * was answered with everybody at 7 or above. This reader works the other way
 * round. It takes the question apart, and claims it only when no word is left
 * unexplained, so a condition it cannot apply means "not mine" and never a
 * figure without that condition.
 *
 * Pure, like [RouteRules]. Subject names are the one thing it needs from the
 * corpus, and the caller hands them in.
 */
object ResultQuestion {

    /** Ends of a range. [closed] is "8 or more" as opposed to "above 8". */
    data class Bound(val value: Double, val closed: Boolean)
    data class Range(val low: Bound? = null, val high: Bound? = null)

    /** What happened in particular subjects: failed, passed, a grade, or (null, empty) just taken. */
    data class InSubject(
        val codes: List<String>,
        val all: Boolean = false,
        val failed: Boolean? = null,
        val grades: List<String> = emptyList(),
    )

    data class Who(
        val sgpa: Range? = null,
        val marks: Range? = null,
        val fails: IntRange? = null,
        /** Failed every graded subject they sat, however many that was. */
        val failedAll: Boolean = false,
        /** Above (true) or below (false) the average SGPA. */
        val aboveAverage: Boolean? = null,
        val result: String? = null,
        val grades: List<String> = emptyList(),
        /** In how many subjects they got one of [grades]. */
        val gradeTimes: IntRange = 1..Int.MAX_VALUE,
        /** Never given any of these. */
        val without: List<String> = emptyList(),
        val subjects: List<InSubject> = emptyList(),
    ) {
        val everyone: Boolean get() = this == Who()
    }

    enum class Column(val sql: String, val label: String) {
        SGPA("sgpa", "SGPA"), MARKS("total_marks", "total marks")
    }
    enum class Stat { AVERAGE, MEDIAN, HIGHEST, LOWEST }

    sealed class Plan {
        data class Count(val who: Who, val list: Boolean) : Plan()
        /** [base] is the group the share is taken of: everybody, or "of those who failed". */
        data class Share(val who: Who, val base: Who) : Plan()
        data class PassFail(val who: Who) : Plan()
        data class Figure(val stat: Stat, val column: Column, val who: Who) : Plan()
        /** Grade entries, not students: one student can hold several. */
        data class Entries(val grades: List<String>, val codes: List<String>) : Plan()
        data class CommonGrade(val most: Boolean, val codes: List<String>) : Plan()
        data class Distribution(val codes: List<String>) : Plan()
        /** Subjects ordered by how many of [grades] they hold; [most] null lists them all. */
        data class SubjectRank(val grades: List<String>, val most: Boolean?, val codes: List<String> = emptyList()) : Plan()
        /** Subjects whose number of [grades] lies in [times]. */
        data class SubjectsWhere(val grades: List<String>, val times: IntRange, val count: Boolean) : Plan()
        data class Subjects(val credit: Int?, val audit: Boolean?, val count: Boolean) : Plan()
        /** [all] when no end of the ranking was asked for. */
        data class SubjectRates(val worstFirst: Boolean, val all: Boolean = false) : Plan()
        data class Credits(val codes: List<String>, val rank: Boolean? = null) : Plan()
        data object Spread : Plan()
        data object MostFails : Plan()
        data object Load : Plan()
        data object FailingGrades : Plan()
    }

    /** [plan] null means not understood; [left] is every word that had no meaning here. */
    class Reading(val plan: Plan?, val left: List<String>, val text: String)

    fun plan(query: String, names: Map<String, List<String>> = emptyMap()): Plan? = read(query, names).plan

    private val WORDS = mapOf(
        "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5",
        "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10",
    )
    private const val N = """(\d+(?:\.\d+)?)"""
    private const val GE = """(?:greater|more|higher) than or equal to|equal to or (?:greater|more|higher) than|at least|atleast|minimum(?: of)?|min(?: of)?|(?:not|no) (?:less|fewer|lower) than|not (?:below|under)|>="""
    private const val LE = """(?:less|lower|fewer) than or equal to|equal to or (?:less|lower|fewer) than|at most|atmost|up ?to|(?:not|no) (?:more|greater|higher) than|not (?:above|over)|maximum(?: of)?|max(?: of)?|<="""
    private const val GT = """(?:more|greater|higher|better|bigger) than|above|over|exceed(?:s|ed|ing)?|cross(?:ed|ing)|beyond|>"""
    private const val LT = """(?:less|lesser|lower|fewer|smaller) than|below|under|<"""
    private const val EQ = """exactly|precisely|equal to|just|only|="""
    private const val UP = """(?:or|and) (?:more|above|higher|better|greater|over|up|upwards)|\+|plus|onwards"""
    private const val DOWN = """(?:or|and) (?:less|below|lower|fewer|under)"""
    private const val BOUND = """(?:($GE)|($LE)|($GT)|($LT)|($EQ)) (?:an? )?$N"""

    private const val COUNTED = """(?:subject|paper|course|exam|backlog|arrear|kt|failure|fail|zfail|ff grade|ff)s?"""
    private const val PEOPLE = """students?|people|candidates?|learners?|pupils?|persons?"""
    private const val SUBJECTS = """(?:subject|paper|course)s?"""

    private val CODE = Regex("""\b(bt[a-z]{2,5})[ -]?(\d{3}[a-z]?)\b""")

    /**
     * Words that carry no condition. A word missing here only costs an answer;
     * a word here that does narrow the question costs a wrong one, so "only",
     * "first", "last", "other", "except" and every negation stay out.
     */
    private val FILLER = (
        "a an the of in on for to at by with within into is are was were be been being do does did have has had having " +
            "there their they them this that these those our we us me i you your my please pls tell show give list name " +
            "find get gets got getting score scored scores scoring secure secured obtain obtained receive received " +
            "achieve achieved earn earned award awarded given gave give recorded hold holds take took taken taking " +
            "taught studied studying enrolled appeared sat attempt attempted many much how number count counts total " +
            "totals tally what whats which who whose whom where when when's among amongst out from and or but also as " +
            "than then any some every all each per wise across entire whole overall combined altogether together " +
            "exam exams examination examinations semester sem term test tests result results record records table " +
            "tables database data college kriet institute batch cohort class university dbatu students student people " +
            "candidates candidate learners pupils persons person individuals anyone subject subjects paper papers " +
            "course courses grade grades mark marks sgpa value values figure exact exactly currently now so far " +
            "carry carries worth lie stand stands standing want know like hi hello hey sir maam actually just really it's its " +
            "distinct different unique separate end final ended finished range lies lying falls fall fell falling between s re there's im final main regular " +
            "single one individual time times occur occurs occurred appear appears used seen assigned written full list " +
            "out names details compare comparison versus vs both either wise more most hand here good bad " +
            "bro bhai yaar lol ok okay thanks thank quickly quick kindly help question thing hmm pl plz u ur r"
        ).split(' ').toSet()

    /** Long words a mistyped one may stand for. Same first letter, one slip. */
    private val SPELL = listOf(
        "students", "student", "failed", "failing", "failures", "passed", "subject", "subjects", "grade", "grades",
        "percentage", "percent", "average", "median", "highest", "lowest", "between", "backlogs", "backlog", "credits",
        "common", "minimum", "maximum", "exactly", "scored",
    )
    private val NOT_A_SLIP = setOf("filed", "study", "greater", "based", "grace", "grader", "passes", "credit", "paused", "score", "fails", "failure")

    private fun spell(word: String): String {
        if (word.length < 5 || word in SPELL || word in FILLER || word in NOT_A_SLIP || !word.all { it.isLetter() }) return word
        return SPELL.firstOrNull { it[0] == word[0] && oneSlip(word, it) } ?: word
    }

    private fun oneSlip(a: String, b: String): Boolean {
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0
        while (i < a.length && i < b.length && a[i] == b[i]) i++
        val x = a.substring(i)
        val y = b.substring(i)
        if (x.isEmpty() || y.isEmpty()) return true
        return x.drop(1) == y.drop(1) || x.drop(1) == y || x == y.drop(1) ||
            (x.length > 1 && y.length > 1 && x[0] == y[1] && x[1] == y[0] && x.drop(2) == y.drop(2))
    }

    /** The question as the reader sees it: lower case, one spelling per idea. */
    private fun normal(query: String): String {
        var s = " " + query.lowercase().replace('’', '\'').replace('–', '-').replace('—', ' ')
            .replace("≥", " >= ").replace("≤", " <= ").replace("&", " and ") + " "
        s = Regex("""\bs\.g\.p\.a\.?|\bc\.g\.p\.a\.?""").replace(s, "sgpa")
        s = Regex("""%""").replace(s, " percent ")
        s = Regex("""per cent\b""").replace(s, "percent")
        s = Regex("""(?<=\d)\s*-\s*(?=\d)""").replace(s, " to ")
        s = Regex("""(?<=[a-z])/(?=[a-z])""").replace(s, " ")
        s = Regex("""(>=|<=|(?<![<>])=|[<>](?!=)|\+)""").replace(s, " $1 ")
        s = Regex("""(?<!\d)\.|\.(?!\d)|[?!,;:"()*\-]""").replace(s, " ")
        s = s.trim().split(Regex("""\s+""")).joinToString(" ") { w -> WORDS[w] ?: spell(w) }
        val same = listOf(
            // How to print the figure, or which one is meant; neither narrows it.
            """\b(?:rounded |round |correct |up |upto |answer )?(?:to|in|with|till|upto) \d decimals?(?: places?| digits?)?\b|\bround(?:ed)?(?: off)?\b""" to "",
            """\band how many(?: (?:$PEOPLE))?(?: have| had)? (?:failed|passed|got|took|fail)(?: in)? (?:it|that|that $SUBJECTS|there)$""" to "and how many",
            """\b[cs]?gpa\b|\bsgpi\b|\bpointers?\b""" to "sgpa",
            """\bn['o]t\b""" to "not",
            """\b(did|do|does|have|has|had|could|can|were|was|is|are)n'?t\b""" to "$1 not",
            """\b(?:no|nos|num) of\b""" to "number of",
            """\btwice\b""" to "2 times",
            """\bthrice\b""" to "3 times",
            """\bcannot\b""" to "can not",
            """\b(?:no one|noone|nobody|not (?:a single|any|1|one) (?:$PEOPLE)|no (?:$PEOPLE)|none(?: of the (?:$PEOPLE))?|zero (?:$PEOPLE)|0 (?:$PEOPLE))\b""" to "znobody",
            """\b(?:everyone|everybody|(?:all|every|each)(?: of)?(?: the)? (?:$PEOPLE)) (?=(?:has |have |had )?(?:pass|clear))""" to "zeverybody ",
            """\b(highest|most|maximum|max|greatest|largest|biggest|highest total) (?:number|count|no) of\b""" to "most",
            """\b(lowest|least|minimum|min|smallest|fewest) (?:number|count|no) of\b""" to "least",
            """\bfailed to (?:pass|clear)\b""" to "zfail",
            """\b(?:not|never|unable to)(?: \w+){0,1} (?:pass(?:ed|ing)?|clear(?:ed|ing)?)\b|\bunsuccessful\b""" to "zfail",
            """\b(?:not|never) (?:fail|failed|flunk|flunked)(?: in)? (?:anything|any(?: of)?(?: the| their)?(?: single)? $SUBJECTS)\b""" to "0 backlog",
            """\b(?:not|never) (?:fail(?:ed|ing)?|flunk(?:ed)?)\b""" to "zpass",
            """\b(?:stuck|stucked) in\b|\bflunk\w*\b""" to "zfail",
            """\bfail(?:ed|s|ing|ure|ures)?\b""" to "zfail",
            """\bpass(?:ed|es|ing)?\b|\bclear(?:ed|ing|s)?\b|\bsuccess(?:ful)?\b""" to "zpass",
            """\b(?:backlogs?|arrears?|a?kts?)\b""" to "backlog",
        )
        for ((from, to) in same) s = Regex(from).replace(s, to)
        return s.replace(Regex("""\s+"""), " ").trim()
    }

    /** Consumes phrases, so what is left at the end is what nobody understood. */
    private class Tape(var s: String) {
        fun take(pattern: String, with: String = " "): MatchResult? {
            val m = Regex(pattern).find(s) ?: return null
            s = (s.substring(0, m.range.first) + " " + with + " " + s.substring(m.range.last + 1))
                .replace(Regex("""\s+"""), " ").trim()
            return m
        }
        fun has(pattern: String) = Regex(pattern).containsMatchIn(s)
    }

    private fun bound(m: MatchResult, from: Int): Range {
        val v = m.groupValues[from + 5].toDouble()
        return when {
            m.groupValues[from].isNotEmpty() -> Range(low = Bound(v, true))
            m.groupValues[from + 1].isNotEmpty() -> Range(high = Bound(v, true))
            m.groupValues[from + 2].isNotEmpty() -> Range(low = Bound(v, false))
            m.groupValues[from + 3].isNotEmpty() -> Range(high = Bound(v, false))
            else -> Range(Bound(v, true), Bound(v, true))
        }
    }

    private fun both(a: Range?, b: Range): Range? = when {
        a == null -> b
        a.low == null && b.high == null -> Range(b.low, a.high)
        a.high == null && b.low == null -> Range(a.low, b.high)
        else -> null
    }

    /** The first range on [tape] whose numbers are followed by [noun]. */
    private fun range(tape: Tape, noun: String, head: String = "", ok: (Double) -> Boolean): Range? {
        val tail = if (noun.isEmpty()) """(?![\d.]| percent)""" else noun
        fun found(p: String) = Regex(p).find(tape.s)
        fun good(m: MatchResult, vararg g: Int) = g.all { ok(m.groupValues[it].toDouble()) }
        val two = """$head(?<!\w)$BOUND (?:(?:but|and|yet) )?$BOUND\b$tail"""
        found(two)?.takeIf { good(it, 6, 12) }?.let { m ->
            both(bound(m, 1), bound(m, 7))?.let { tape.take(two); return it }
        }
        for (p in listOf(
            """$head\b(?:in )?(?:between|from) $N (?:and|to) $N\b$tail""",
            """$head\b(?:in the )?(?:range(?: of)? )?$N to $N\b$tail""",
        )) found(p)?.takeIf { good(it, 1, 2) }?.let {
            tape.take(p)
            val v = listOf(it.groupValues[1].toDouble(), it.groupValues[2].toDouble()).sorted()
            return Range(Bound(v[0], true), Bound(v[1], true))
        }
        val post = """$head(?<![\d.])$N(?: ($UP)| ($DOWN))(?!\w)$tail"""
        found(post)?.takeIf { good(it, 1) }?.let {
            tape.take(post)
            val b = Bound(it.groupValues[1].toDouble(), true)
            return if (it.groupValues[2].isNotEmpty()) Range(low = b) else Range(high = b)
        }
        val pre = """$head(?<!\w)$BOUND\b$tail"""
        found(pre)?.takeIf { good(it, 6) }?.let {
            tape.take(pre)
            return bound(it, 1)
        }
        return null
    }

    private fun Range.whole(): IntRange {
        val lo = low?.let { if (it.closed) kotlin.math.ceil(it.value).toInt() else kotlin.math.floor(it.value).toInt() + 1 } ?: 0
        val hi = high?.let { if (it.closed) kotlin.math.floor(it.value).toInt() else kotlin.math.ceil(it.value).toInt() - 1 } ?: Int.MAX_VALUE
        return lo..hi
    }

    fun read(query: String, names: Map<String, List<String>> = emptyMap()): Reading {
        val tape = Tape(normal(query))
        val text = tape.s
        val fail = Grades.FAIL_GRADES.toList()

        // --- subjects named by code or by name
        val named = ArrayList<List<String>>()
        fun mark(codes: List<String>): String { named += codes; return "zsub${named.size - 1}" }
        while (true) {
            val m = CODE.find(tape.s) ?: break
            tape.s = tape.s.replaceRange(m.range, mark(listOf((m.groupValues[1] + m.groupValues[2]).uppercase())))
        }
        for ((name, codes) in names.entries.sortedByDescending { it.key.length }) {
            val m = Regex("""\b${Regex.escape(name)}\b""").find(tape.s) ?: continue
            tape.s = tape.s.replaceRange(m.range, mark(codes))
        }
        while (tape.take("""\b(?:the )?$SUBJECTS (?=zsub)""") != null) Unit
        while (tape.take("""(?<=zsub\d )(?:the )?$SUBJECTS\b""") != null) Unit

        // --- grades. Two letters are also words ("ex students"), hence the evidence asked for.
        val scale = (Grades.GRADE_POINTS.keys + Grades.AUDIT_GRADES).joinToString("|") { it.lowercase() }
        val gradeWord = tape.has("""\bgrades?\b""")
        val upper = Regex("""\b(?:${scale.uppercase()})(?:'?s)?\b""").findAll(query).map { it.value.lowercase() }.toSet()
        tape.s = tape.s.split(' ').let { ws ->
            ws.mapIndexed { i, w ->
                val g = Regex("""($scale)(?:'?s)?""").matchEntire(w)?.groupValues?.get(1)
                val led = ws.getOrNull(i - 1) in setOf("got", "get", "scored", "secured", "received", "an", "with")
                if (g != null && (gradeWord || w in upper || led)) "zgr$g" else w
            }.joinToString(" ")
        }
        val points = Grades.GRADE_POINTS.mapKeys { it.key.lowercase() }
        fun span(r: (Double) -> Boolean) = Grades.GRADE_POINTS.filterValues(r).keys.toList()
        val letter = """(?:the )?(?:grades? )?(?:an? )?zgr(\w\w)(?: grades?)?"""
        var grades: List<String> = emptyList()
        var without: List<String> = emptyList()
        tape.take("""\b(?:not (?:get|got|have|had|score|scored|receive|received|secure|secured)|never got|without|no|0)(?: any| a| an| single| even)* (?:grades? )?zgr(\w\w)(?: grades?)?""")
            ?.let { without = listOf(it.groupValues[1].uppercase()) }
        run {
            tape.take("""\bbetween $letter and $letter""")?.let { m ->
                val v = listOf(m.groupValues[1], m.groupValues[2]).mapNotNull { points[it] }.sorted()
                if (v.size == 2) grades = span { it in v[0]..v[1] }
                return@run
            }
            tape.take("""$letter(?: ($UP)| ((?:or|and) (?:less|below|lower|worse|under)))(?!\w)""")?.let { m ->
                val p = points[m.groupValues[1]] ?: return@let
                grades = span { if (m.groupValues[2].isNotEmpty()) it >= p else it <= p }
                return@run
            }
            tape.take("""(?<!\w)(?:($GE)|($LE)|($GT)|($LT|worse than)) $letter""")?.let { m ->
                val p = points[m.groupValues[5]] ?: return@let
                val g = m.groupValues
                grades = span { if (g[1].isNotEmpty()) it >= p else if (g[2].isNotEmpty()) it <= p else if (g[3].isNotEmpty()) it > p else it < p }
                return@run
            }
        }
        var gradeTimes = 1..Int.MAX_VALUE
        if (grades.isEmpty()) range(tape, """(?= (?:times )?zgr)""") { it == Math.floor(it) }?.let { gradeTimes = it.whole() }
        for (head in listOf("""(?<=zgr\w\w in )""", """(?<=zgr\w\w grade in )""", """(?<=zgr\w\w grades in )""")) {
            range(tape, " $SUBJECTS\\b", head) { it == Math.floor(it) }?.let { gradeTimes = it.whole() }
        }
        range(tape, " times\\b", """(?<=zgr\w\w )""") { it == Math.floor(it) }?.let { gradeTimes = it.whole() }
        val counted = tape.has("""(?:how many|number of|count of|count|total|how many times) (?:times )?(?:of )?(?:the )?(?:grades? )?zgr""") ||
            (tape.has("""\bhow many times\b""") && tape.has("zgr"))
        val single = ArrayList<String>()
        val allGrades = tape.has("""zgr\w\w (?:grades? )?and (?:an? )?(?:grade )?zgr""") && !tape.has("""\b(?:either|or)\b""")
        while (true) {
            val m = tape.take("""\bzgr(\w\w)\b""", "zgrade") ?: break
            single += m.groupValues[1].uppercase()
        }
        val muddled = grades.isNotEmpty() && single.isNotEmpty()
        if (grades.isEmpty()) grades = single.distinct()
        if (grades.isEmpty() && tape.take("""\bzfail grades?\b""", "zfail zgrade") != null) Unit
        tape.take("""\bzfail (?=zgrade)""")?.takeIf { grades == fail }

        if (Regex("""^(?:(?:what|is|was|s|the) )*most $SUBJECTS(?: (?:zfail|that|a|an|any|single|1|has|have|by|was|were|which|the|$PEOPLE))+$""").matches(tape.s) && tape.has("zfail")) {
            return Reading(Plan.MostFails, emptyList(), text)
        }
        if (Regex("""\bhow many $SUBJECTS (?:does|do|did|has|have)(?: a| an| any| each| every| 1| the)? (?:$PEOPLE)(?: (?:take|took|have|study|studied))?(?: in (?:a|the|this|each|1) (?:semester|sem|exam))?$""").containsMatchIn(tape.s)) {
            return Reading(Plan.Load, emptyList(), text)
        }
        // "Minimum marks to pass" is a rule, not a figure in these tables, and so is "can a student...".
        if (tape.has("""\b(?:to|for) (?:zfail|zpass)\b|^(?:can|could|may|should|will|would|must|do|if|when|why|how do|how does|how can) (?!you|u\b)""")) {
            return Reading(null, listOf("rule"), text)
        }
        tape.take("""^(?:can|could|will|would) (?:you|u)\b""")
        tape.take("""\btop \d+ (?=$SUBJECTS\b.*\bzfail\b)""", "most")
        if (Regex("""^(?:which|what)(?: (?:is|are))?(?: the)? grades?(?: (?:is|are|counts?|counted|as|considered|a|the|means?))* (?:zfail|zpass)$|^(?:which|what)(?: (?:is|are))?(?: the)? (?:zfail|zpass) grades?$""").matches(tape.s)) {
            return Reading(Plan.FailingGrades, emptyList(), text)
        }

        // --- what is being counted
        val noAudit = tape.take("""\b(?:apart from|leaving out|leave out|excluding|exclude|except(?: for)?|ignoring|ignore|other than|not counting|without|barring|besides|aside from|not including|non)(?: the| any)? audits?(?: (?:entries|entry|marks?|grades?|ones|$SUBJECTS))?\b""") != null
        val audit = tape.take("""\baudit(?:ed|s)?\b""") != null
        val bySubject = tape.take("""\b(?:per $SUBJECTS|$SUBJECTS wise|(?:by|for each|in each|each|for every|in every) $SUBJECTS)\b""", "zper") != null &&
            !Regex("""zfail (?:in )?(?:each|every)""").containsMatchIn(text)
        // "subjects each of them failed" and "failed two subjects" name no subject to look for.
        val subjectHead = bySubject || tape.has("""\b(?:which|what|how many|number of|count(?: of)?|list|name|show)(?: of)?(?: the| all| all the| were the| is the| are the)?(?: different| distinct| unique| theory| most| least| hardest| \d+ credit| \d+ credits)? $SUBJECTS\b""") ||
            tape.has("""\b(?:$SUBJECTS) (?:with|having|where|in which|that|which|has|have|had)\b""") ||
            tape.has("""^(?:the )?(?:most|least) \w+ $SUBJECTS\b""")
        val studentHead = !subjectHead || tape.has("""\bhow many (?:$PEOPLE)\b|\bwhich (?:$PEOPLE)\b|^(?:$PEOPLE)\b""") && !bySubject &&
            !tape.has("""\b(?:which|what) $SUBJECTS\b""")
        val countWord = tape.has("""\b(?:how many|number of|count|total|tally|how much)\b""")
        val sgpaWord = tape.has("""\bsgpa\b""")
        val marksWord = tape.has("""\bmarks?\b""")
        var sgpa: Range? = null
        var marks: Range? = null
        // A number written next to its own word is settled first: in "more than 8
        // sgpa failed" the 8 would otherwise be read as a count of failures.
        for (unit in listOf("sgpa", """(?:total )?marks?""")) {
            val ok = { v: Double -> if (unit == "sgpa") v <= 10.0 else v > 10.0 }
            val r = range(tape, " $unit\\b", ok = ok)
                ?: range(tape, "", """\b$unit (?:(?:is|of|was|score|that|which|are|lies|in|the) ){0,3}""", ok) ?: continue
            if (unit == "sgpa") sgpa = r else marks = r
        }
        while (tape.take("""\b(?:sgpa|total marks|marks|mark)\b""") != null) Unit
        val versusAverage = if (sgpaWord && !marksWord) {
            tape.take("""(?<!\w)(?:($GT)|($LT)) (?:the |their )*(?:class |college |overall |batch )?(?:average|mean|avg)\b""")?.let { it.groupValues[1].isNotEmpty() }
        } else null
        if (sgpaWord && !marksWord && Regex("""^(?:(?:what|is|s|the) )*(?:(?:difference|gap) between (?:the )?(?:highest|maximum|max|top|best) and (?:the )?(?:lowest|minimum|min|bottom|worst)|(?:range|spread) of)$""").matches(tape.s)) {
            return Reading(Plan.Spread, emptyList(), text)
        }
        val credits = tape.has("""\bcredits?\b""")
        val credit = tape.take("""\b(\d) credits?\b""")?.groupValues?.get(1)?.toInt()
        while (tape.take("""\bcredits?(?: points?| hours?)?\b""") != null) Unit

        // --- how many subjects failed, or, for a question about subjects, how often
        var fails: IntRange? = null
        var times: IntRange? = null
        var failedAll = false
        val whole = { v: Double -> v == Math.floor(v) }
        if (tape.take("""\bznobody\b""") != null) {
            if (subjectHead) times = 0..0 else return Reading(null, listOf("nobody"), text)
        }
        val everybody = tape.take("""\bzeverybody (?:has |have |had )?zpass\b|\b100 percent zpass\b|\bzpass 100 percent\b""") != null
        if (everybody) {
            if (subjectHead) times = 0..0 else return Reading(null, listOf("everybody"), text)
        }
        val clean = """\b(?:no|0|zero|nil|not have any|not have a|without(?: any| a)?|free of) (?:$COUNTED|zfail zgrade)(?: $SUBJECTS)?\b|\bbacklog free\b|\bzpass(?: in)? (?:all|every|each)(?: of)?(?: the| their)?(?: \d+)?(?: $SUBJECTS)?(?!\w)|\bzpass everything\b"""
        if (!subjectHead || studentHead) tape.take(clean)?.let { fails = 0..0 }
        else tape.take("""\b(?:no|0|zero|nil|without(?: any| a)?) (?:zfail|backlog|zgrade)s?(?: zgrade)?\b""")?.let { times = 0..0 }
        if (subjectHead && !studentHead) {
            val noun = """(?= (?:$PEOPLE|zfail|zpass|backlog|times|zgrade)\b)"""
            if (times == null) range(tape, noun, ok = whole)?.let { times = it.whole() }
        } else if (tape.take("""\bzfail (?:in )?(?:all|every|each)(?: of)?(?: the| their)?(?: \d)? $SUBJECTS\b|\bzfail (?:in )?everything\b""") != null) {
            failedAll = true
        } else {
            val near = """(?: (?:zfail|different|live|of|the|their|or more|active)){0,2} $COUNTED\b"""
            if (tape.has("zfail|backlog")) {
                if (fails == null) range(tape, near, ok = whole)?.let { fails = it.whole() }
                if (fails == null) tape.take("""\b(?:1 or more|any|some|a|an) $SUBJECTS\b""")?.let { fails = 1..Int.MAX_VALUE }
                if (fails == null) tape.take("""\b(?:multiple|several)(?: $COUNTED)?\b""")?.let { fails = 2..Int.MAX_VALUE }
                if (fails == null) tape.take("""\b(?:a )?(?:only |just )?(?:a )?single $COUNTED\b""")?.let { fails = 1..1 }
                if (fails == null) tape.take("""(?<![\d.])(\d+) $COUNTED\b""")?.let { val n = it.groupValues[1].toInt(); fails = n..n }
                if (fails == null && !sgpaWord && !marksWord) range(Tape(tape.s), "", ok = whole)?.let { r ->
                    // "failed in three or more", with the noun left unsaid.
                    val before = tape.s
                    range(tape, "", ok = whole)
                    if (Regex("""zfail(?: in)?""").containsMatchIn(before)) fails = r.whole()
                }
                if (fails == null && !sgpaWord && !marksWord) tape.take("""(?<=zfail )(?:in )?(\d)(?![\d.]| times)""")?.let { val n = it.groupValues[1].toInt(); fails = n..n }
                // The noun may come before: "with failed subjects more than two".
                if (fails == null) tape.take("""\bbacklog\b""")?.let { fails = 1..Int.MAX_VALUE }
            }
        }

        // --- SGPA and marks
        fun sgpaScale(v: Double) = v <= 10.0
        repeat(2) {
            if (sgpaWord || tape.has("""\bscor\w+\b""")) range(tape, "", ok = ::sgpaScale)?.let { r -> sgpa = both(sgpa, r) ?: return Reading(null, listOf("range"), text) }
            if (marksWord || tape.has("""\bscor\w+\b""")) range(tape, "") { it > 10.0 }?.let { r -> marks = both(marks, r) ?: return Reading(null, listOf("range"), text) }
        }

        // --- what happened in the named subjects
        val inSubjects = ArrayList<InSubject>()
        val onlyHere = tape.has("""\bzfail only (?:in )?zsub|\bzfail (?:in )?only zsub""") && tape.take("""\bonly\b""") != null
        val unionWord = tape.has("""\b(?:either|or)\b""")
        val bothWord = tape.has("""\bboth\b""")
        val listOfSubs = """(?:both |either )?(zsub\d(?:(?: and| or| and in| or in|) zsub\d)*)"""
        fun codesIn(s: String) = Regex("""zsub(\d)""").findAll(s).map { named[it.groupValues[1].toInt()] }.toList()
        val versus = tape.has("""\b(?:compare|versus|vs|comparison|respectively)\b|\bwhich of\b|\bwhich 1\b""")
        val many = Regex("""zsub\d""").findAll(tape.s).count()
        val clause = """\b(zfail|zpass)(?: (?:in|the|at|exam|for|of)){0,3} $listOfSubs"""
        val clauses = Regex(clause).findAll(tape.s).count()
        var perCode: List<String> = emptyList()
        if (clauses >= 2 || (clauses == 1 && (many == 1 || bothWord || unionWord) && !versus)) {
            while (true) {
                val m = tape.take(clause) ?: break
                val groups = codesIn(m.groupValues[2])
                val failed = m.groupValues[1] == "zfail"
                if (groups.size > 1 && bothWord) groups.forEach { inSubjects += InSubject(it, failed = failed) }
                else inSubjects += InSubject(groups.flatten(), failed = failed)
            }
        }
        if (tape.has("zsub")) {
            val groups = codesIn(tape.s)
            while (tape.take("""zsub\d""") != null) Unit
            if (groups.size > 1 && !bothWord && !unionWord || versus) perCode = groups.flatten()
            else {
                val failed = if (tape.take("""\bzfail\b""") != null) true else if (tape.take("""\bzpass\b""") != null) false else null
                if (groups.size > 1 && bothWord) groups.forEach { inSubjects += InSubject(it, failed = failed, grades = if (failed == null) grades else emptyList()) }
                else inSubjects += InSubject(groups.flatten(), failed = failed, grades = if (failed == null) grades else emptyList())
            }
        }
        if (grades.isNotEmpty() && inSubjects.isNotEmpty() && inSubjects.all { it.grades.isEmpty() }) {
            // "Passed BTCOC501 with AA".
            val one = inSubjects.singleOrNull() ?: return Reading(null, listOf("grades"), text)
            val passes = grades.none { it in fail }
            if (one.failed == passes) return Reading(null, listOf("grades"), text)
            inSubjects[0] = one.copy(failed = null, grades = grades)
        }
        val codes = (perCode + inSubjects.flatMap { it.codes }).distinct()

        // --- figures
        // "Pass percentage of X" measures passing within X; "percentage of X who passed" is the same
        // figure for everybody, and different as soon as X is narrowed.
        val measure = tape.take("""\b(zfail|zpass) (?:percent(?:age)?|rate)\b""", "percent")?.groupValues?.get(1)
        val percent = tape.take("""\b(?:percent(?:age)?|proportion|share|fraction|rate|ratio)\b""") != null
        tape.take("""\bpercent(?:age)?\b""")
        val split = tape.take("""\b(?:distribution|breakdown|break up|spread|split|break down)\b""") != null
        val common = tape.take("""\b(?:common(?:ly)?|frequent(?:ly)?|often|popular)\b""") != null
        val rare = tape.take("""\b(?:rarest|rare)\b""") != null
        val average = tape.take("""\b(?:average|mean|avg)\b""") != null
        val median = tape.take("""\bmedian\b""") != null
        val high = tape.take("""\b(?:highest|maximum|max|greatest|top|best|largest)\b""") != null
        val low = tape.take("""\b(?:lowest|minimum|min|smallest|worst|bottom)\b""") != null
        val least = tape.take("""\b(?:least|fewest)\b""") != null || rare
        val most = !least && tape.take("""\bmost\b""") != null
        val gradeHead = tape.has("""\b(?:which|what)(?: \w+)? grades?\b|\bgrades? (?:is|was|did)\b""") && grades.isEmpty()
        val eachGrade = tape.has("""\b(?:each|every|per|by) (?:letter )?grade\b|\bgrade wise\b""")
        tape.take("""\bletter\b""")
        val hard = tape.take("""\b(?:hardest|toughest)\b""") != null

        // --- the group a share is taken of, then a plain pass or fail
        val resultWord = { w: String -> if (w == "zfail") "FAIL" else "PASS" }
        var base = Who()
        if (measure != null) {
            if (tape.has("zfail|zpass") || inSubjects.any { it.failed != null }) return Reading(null, listOf("rate"), text)
        }
        val rest = sgpa != null || versusAverage != null || marks != null || fails != null || grades.isNotEmpty() || without.isNotEmpty() || inSubjects.isNotEmpty()
        // "What percentage of students failed 2 or more" says "failed" once, and it is the condition.
        val twice = fails == null && inSubjects.none { it.failed != null } || Regex("zfail|zpass|backlog").findAll(text).count() > 1
        if (percent && rest && measure == null && twice) tape.take("""\b(?:among|amongst|out of|of)(?: all)?(?: the| those)*(?: (?:$PEOPLE))?(?: who| that)?(?: have| had)? (zfail|zpass)\b""")
            ?.let { base = Who(result = resultWord(it.groupValues[1])) }
        val failWord = tape.take("""\bzfail\b""") != null || measure == "zfail"
        val passWord = tape.take("""\bzpass\b""") != null || measure == "zpass"
        while (tape.take("""\b(?:zfail|zpass|zgrade|zper)\b""") != null) Unit
        if (perCode.isNotEmpty() || codes.size > 1) tape.take("""\b(?:more|higher|fewer|less|lower)\b""")

        val left = tape.s.split(' ').filter { it.isNotEmpty() && it.trim('\'').removeSuffix("'s") !in FILLER }
        fun none(vararg why: String) = Reading(null, left + why, text)
        if (left.isNotEmpty() || ' ' !in text || muddled || allGrades && !counted) return none()
        fun ok(p: Plan) = Reading(p, left, text)

        val failGroup = if (failWord && fails == null) "FAIL" else if (passWord && fails == null) "PASS" else null
        if (failWord && passWord && (!sgpa.isNull() || fails != null)) return none("both")
        val who = Who(
            sgpa = sgpa, marks = marks, aboveAverage = versusAverage,
            fails = if (onlyHere) 1..1 else fails,
            failedAll = failedAll,
            result = failGroup.takeIf { !(failWord && passWord) },
            grades = if (inSubjects.isEmpty()) grades else emptyList(),
            gradeTimes = gradeTimes,
            subjects = inSubjects,
            without = without,
        )
        if (gradeTimes != 1..Int.MAX_VALUE && (who.grades.isEmpty() || subjectHead && !studentHead || gradeTimes.first == 0)) return none("times")
        if (without.isNotEmpty() && (codes.isNotEmpty() || subjectHead && !studentHead)) return none("without")
        if (measure != null && rest && !(subjectHead && !studentHead) && perCode.isEmpty()) {
            if (average || median || high || low || most || least) return none("rate")
            val only = inSubjects.singleOrNull()?.takeIf { Who(subjects = listOf(it)) == who.copy(result = null) }
            return ok(
                if (only != null) Plan.Share(Who(subjects = listOf(only.copy(failed = measure == "zfail"))), Who())
                else Plan.Share(Who(result = resultWord(measure)), who.copy(result = null)),
            )
        }
        val direction = if (most || high) true else if (least || low) false else null

        // --- questions whose answer is a subject
        if (subjectHead && !studentHead) {
            if (sgpa != null || versusAverage != null || marks != null || fails != null || average || median || base != Who()) return none("subjects")
            if (credits || audit || credit != null) {
                if (failWord || passWord || grades.isNotEmpty() || times != null || codes.isNotEmpty()) return none("credits")
                if (direction != null) return ok(Plan.Credits(emptyList(), direction))
                return ok(if (audit || credit != null) Plan.Subjects(credit, true.takeIf { audit }, countWord) else Plan.Credits(emptyList()))
            }
            if (hard && grades.isEmpty() && !failWord && !passWord) return ok(Plan.SubjectRates(true))
            if (percent && grades.isEmpty() && failWord != passWord && times == null && codes.isEmpty()) {
                val top = direction != false
                return if (direction == null) ok(Plan.SubjectRates(true, all = true)) else ok(Plan.SubjectRates(worstFirst = top == failWord))
            }
            if (percent || hard) return none("rate")
            val what = if (grades.isNotEmpty()) grades else if (failWord || times == 0..0) fail else null
            if (what != null && passWord) return none("both")
            if (what == null) {
                if (passWord || codes.isNotEmpty() || times != null || direction != null || common) return none("subjects")
                return ok(Plan.Subjects(null, false.takeIf { noAudit }, countWord))
            }
            if (codes.isNotEmpty()) return ok(Plan.SubjectRank(what, direction, codes))
            times?.let { return ok(Plan.SubjectsWhere(what, it, countWord)) }
            if (direction == null && !bySubject) return ok(Plan.SubjectsWhere(what, 1..Int.MAX_VALUE, countWord))
            return ok(Plan.SubjectRank(what, direction))
        }
        if (times != null || hard) return none("times")

        // --- questions whose answer is a grade
        if (grades.isEmpty() && without.isEmpty() && !failWord && !passWord && sgpa == null && marks == null && fails == null && gradeWord) {
            if (common || gradeHead && (most || least)) return ok(Plan.CommonGrade(!least, codes))
            if (split || eachGrade) return ok(Plan.Distribution(codes))
            return none("grade")
        }
        if (common) return none("common")

        if (credits) {
            if (credit != null || rest && inSubjects.any { it.failed != null || it.grades.isNotEmpty() } || sgpa != null || marks != null || fails != null || failWord || passWord || grades.isNotEmpty() || direction != null || percent || average) return none("credits")
            return ok(Plan.Credits(codes))
        }

        if (Regex("""\b(?:how many|(?:total )?(?:number|count) of|total)(?: total)? (?:zfail|backlog)s?\b""").containsMatchIn(text) &&
            Regex("""(?:failure|fail|backlog|arrear|kt)s\b""", RegexOption.IGNORE_CASE).containsMatchIn(query) &&
            !Regex("""\b(?:$PEOPLE)\b""").containsMatchIn(text) && perCode.isEmpty() &&
            (who == Who(result = "FAIL") || who == Who(fails = 1..Int.MAX_VALUE) || who == Who(subjects = listOf(InSubject(codes, failed = true))))
        ) return ok(Plan.Entries(fail, codes))
        if (counted && sgpa == null && marks == null && fails == null && !failWord && !passWord && !percent && !average) {
            return ok(Plan.Entries(grades, codes))
        }

        // --- figures over students
        val stats = listOf(average, median, high, low).count { it }
        if (most && !average) {
            return none("most")
        }
        if (stats > 0 || least) {
            if (stats != 1 || least || percent || split || perCode.isNotEmpty() || !(sgpaWord xor marksWord)) return none("figure")
            val stat = if (average) Stat.AVERAGE else if (median) Stat.MEDIAN else if (high) Stat.HIGHEST else Stat.LOWEST
            // Who holds it is a ranking, and the rankings are SqlTemplates' own.
            if ((high || low) && Regex("""\b(?:who|which|list|students? with|top \d+|\d+)\b""").containsMatchIn(text)) return none("ranking")
            // Bare "minimum CGPA" or "maximum marks" is usually asking for a rule.
            if ((high || low) && who.everyone && Regex("""\b(?:minimum|min|maximum|max)\b|\bmarks?\b""").containsMatchIn(text) &&
                !Regex("""\b(?:$PEOPLE|any\w+|scor\w+|got|obtained|secured|total|achieved|recorded|value)\b""").containsMatchIn(text)
            ) return none("rule")
            return ok(Plan.Figure(stat, if (sgpaWord) Column.SGPA else Column.MARKS, who))
        }
        if (perCode.isNotEmpty()) {
            if (sgpa != null || marks != null || fails != null || passWord || percent) return none("compare")
            val what = if (grades.isNotEmpty()) grades else if (failWord) fail else return none("compare")
            return ok(Plan.SubjectRank(what, null, perCode))
        }
        if (failWord && passWord) return if (who == Who() && !percent || percent && who == Who()) ok(Plan.PassFail(Who())) else none("both")
        if (split) return none("split")
        if (percent) return if (who.everyone) none("rate") else ok(Plan.Share(who, base))

        if (Regex("""\bhow many $SUBJECTS\b""").containsMatchIn(text) && who.everyone) return ok(Plan.Load)
        val bare = Regex("""\b(?:sgpa|marks?|grades?|scor\w+|records?|results?)\b""").containsMatchIn(text)
        if (who.everyone && (bare || !countWord || !Regex("""\b(?:$PEOPLE)\b""").containsMatchIn(text))) return none("nothing")
        // A lone "pass" or "fail" is as often a rule as a count ("pass marks").
        val asks = countWord || Regex("""\b(?:who|which|list|show|name|give|tell|$PEOPLE)\b""").containsMatchIn(text)
        if (!asks) return none("no question")
        // "How many marks for an AA" and "marks of those who failed" want the marks, not a head count.
        if (marksWord && marks == null || sgpaWord && sgpa == null && versusAverage == null) return none("which figure")
        // "Students with a backlog" on its own is as likely to be about the backlog policy.
        if (who == Who(fails = 1..Int.MAX_VALUE) && Regex("""^(?:$PEOPLE) with(?: a)? backlog$""").matches(text)) return none("no question")
        val list = !Regex("""\b(?:how many|number of|count|total|tally)\b""").containsMatchIn(text) || Regex("""\b(?:list|names|who are)\b""").containsMatchIn(text)
        return ok(Plan.Count(who, list))
    }

    private fun Any?.isNull() = this == null

    // --- a condition the keyword templates did not see ---------------------

    /** Words the templates in [SqlTemplates] do read, beyond the ones above. */
    private val TEMPLATE_WORDS = Regex(
        """top\w*|rank\w*|high\w*|low\w*|worst|bottom|best|most|least|sgpa|struggl\w*|hard\w*|tough\w*|difficult\w*|weak\w*|poor\w*|badly""" +
            """|doing|going|perform\w*|fare\w*|faring|done|over(?:all|view)|summar\w*|absent\w*|miss\w*|sit|write|written|seat|cancel\w*""" +
            """|supplement\w*|re-?exam\w*|supply|attend\w*|also|rates?|ratio"""
    )
    private val LEADS = (
        "in from of for at by with within under during since before after among amongst who that whose having where when " +
            "to are is were was did do does named called many which zfail zpass except excluding only besides plus"
        ).split(' ').toSet()
    private val LINKS = "the a an their our my all any some only both".split(' ').toSet()
    /** Does a word like "first" or "last" narrow this, whatever else was said about the answer? */
    fun narrows(word: String) = NARROWING.matches(word) && word.toDoubleOrNull() == null

    private val NARROWING = Regex(
        """not|never|no|without|except\w*|exclud\w*|other|others|only|last|previous|next|first|second|third|fourth|fifth|former|new|old|ago|\d+(?:\.\d+)?"""
    )

    /**
     * The words that narrow [query] and that no figure here can apply: "girls",
     * "last year", "in semester 3", "from Pune".
     *
     * Not every unknown word. "Is the pass rate good or bad" has a right answer,
     * and so has a question with a stray "bro" in it, so a word counts only
     * where a condition is written: after a preposition, "who", "how many" or
     * the verb, or in front of "students".
     */
    fun unapplied(query: String, names: Map<String, List<String>> = emptyMap()): List<String> {
        val r = read(query, names)
        return if (r.plan != null) emptyList() else unapplied(r)
    }

    /** Every word was understood and a subject was named, but not a combination that can be worked out. */
    fun tangled(query: String, names: Map<String, List<String>> = emptyMap()): Boolean {
        val r = read(query, names)
        return r.plan == null && unapplied(r).isEmpty() &&
            (CODE.containsMatchIn(r.text) || names.keys.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(r.text) })
    }

    /**
     * Those words again, when the question would be a results question without
     * them: "what percentage of girls have SGPA above 7". Left to itself it
     * matches nothing and reads out a notice instead.
     */
    fun narrowedBy(query: String, names: Map<String, List<String>> = emptyMap()): List<String> {
        if (ELSEWHERE.containsMatchIn(query)) return emptyList()
        val r = read(query, names)
        if (!FIGURE.containsMatchIn(r.text)) return emptyList()
        val words = if (r.plan != null) emptyList() else unapplied(r)
        if (words.isEmpty()) return emptyList()
        val rest = r.text.split(' ').filter { it !in words }.joinToString(" ")
        val who = when (val p = plan(rest.replace("zfail", "failed").replace("zpass", "passed"), names)) {
            is Plan.Count -> p.who
            is Plan.Share -> p.who
            is Plan.Figure -> p.who
            else -> return emptyList()
        }
        return if (who.everyone) emptyList() else words
    }

    private val FIGURE = Regex(
        """\b(?:how many|number of|count|percent(?:age)?|share|proportion|fraction|average|mean|median|(?:which|list|show)(?: the| all)* (?:$PEOPLE))\b"""
    )

    /** Subjects the notices cover, where a CGPA is an entry rule and not a result. */
    private val ELSEWHERE = Regex(
        """scholarship|freeship|placement|\bdrives?\b|compan|\bfees?\b|hostel|attendance|eligib|\bgrants?\b|\bmerit\b""" +
            """|librar|admission|\bapply|\bregist|\bloan|requir|\bneed|certificate|\blimit|allow""",
        RegexOption.IGNORE_CASE
    )

    private fun unapplied(r: Reading): List<String> {
        val loose = r.left.toSet()
        val words = r.text.split(' ')
        fun unknown(w: String) = w in loose && !TEMPLATE_WORDS.matches(w)
        return words.filterIndexed { i, w ->
            if (!unknown(w)) return@filterIndexed false
            if (NARROWING.matches(w)) return@filterIndexed true
            var b = i - 1
            while (b >= 0 && words[b] !in LEADS && (unknown(words[b]) || words[b] in LINKS)) b--
            var f = i + 1
            while (f < words.size && unknown(words[f])) f++
            b >= 0 && words[b] in LEADS || words.getOrNull(f)?.let { Regex(PEOPLE).matches(it) } == true
        }.distinct()
    }
}
