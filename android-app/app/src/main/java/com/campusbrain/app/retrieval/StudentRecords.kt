package com.campusbrain.app.retrieval

import com.campusbrain.app.answer.PremiseCheck
import com.campusbrain.app.data.Route

/**
 * The college's results tables, `students` and `student_subjects`.
 *
 * Moved out of [QueryRouter] line for line. The fixed questions stay as code in
 * [SqlTemplates] on purpose: their order and their exceptions are the measured
 * part, and a pack that restated them as data could only get them wrong. What
 * the college pack owns is the scale they count with.
 */
class StudentRecords(private val tabular: TabularQueries) : RecordsEngine {

    override fun route(query: String): Pair<Route, String>? =
        RouteRules.classify(query, tabular.subjectNames)

    override fun premise(query: String): String? = PremiseCheck.gradeScale(query)

    override fun answer(
        query: String,
        trace: MutableList<Pair<String, String>>,
    ): RecordsEngine.Reply {
        var answer = ""
        // A deterministic template first: no generation, exact SQL. Note
        // resolve(), not match(): a template that answers only part of the
        // question has to say so. See SqlTemplates.Resolution.Partial --
        // the caveat below is the obligation that contract creates, and
        // this is the only place that discharges it.
        when (val resolved = SqlTemplates.resolve(query, tabular.subjectNames)) {
            is SqlTemplates.Resolution.Answered -> {
                unapplied(resolved.match.name, query, trace)?.let { return it }
                val r = resolved.match.run(tabular)
                trace += "template" to r.template
                trace += "debug_sql" to r.debugSql
                answer = r.answer
            }
            is SqlTemplates.Resolution.Partial -> {
                unapplied(resolved.match.name, query, trace, partial = true)?.let { return it }
                val r = resolved.match.run(tabular)
                trace += "template" to r.template + " (partial)"
                trace += "constraint_guard" to
                    "not evaluated: " + resolved.ignored.joinToString(", ") { it.name }
                trace += "debug_sql" to r.debugSql
                answer = r.answer + "\n\n" + SqlTemplates.caveat(resolved.ignored)
            }
            SqlTemplates.Resolution.None -> {
                val intent = TabularIntent.classify(query)
                trace += "intent" to intent.kind
                SqlTemplates.INTENT_TEMPLATES[intent.kind]?.let { name ->
                    if (SqlTemplates.unmodelled(name, query).isEmpty()) unapplied(name, query, trace)?.let { return it }
                }
                answer = runIntent(intent, query, trace)
                if (answer.isBlank()) {
                    val words = ResultQuestion.narrowedBy(query, tabular.subjectNames)
                    if (words.isNotEmpty()) return held("no template", words, query, trace)
                }
                // The intent cascade runs real SQL too, so it owes the
                // same declaration. Without this, "how many students below
                // 6 SGPA are in the hostel" lists all 25 students below 6
                // and never mentions the hostel -- the template path's
                // defect, reached through the other door.
                val ignored = SqlTemplates.unmodelled(
                    SqlTemplates.INTENT_TEMPLATES[intent.kind], query
                )
                if (answer.isNotBlank() && ignored.isNotEmpty()) {
                    trace += "constraint_guard" to
                        "not evaluated: " + ignored.joinToString(", ") { it.name }
                    answer = answer + "\n\n" + SqlTemplates.caveat(ignored)
                }
            }
        }
        return RecordsEngine.Reply(answer)
    }

    /**
     * The reply when [template] matched and the question narrows it by
     * something the results do not record: "how many girls failed" is not 35.
     * Null when nothing is left out.
     *
     * The caveat on a partial match covers the conditions named in
     * [SqlTemplates.Constraint]. This is for all the others, which nobody can
     * list, and there the figure is held back instead of shown with a warning.
     */
    private fun unapplied(
        template: String,
        query: String,
        trace: MutableList<Pair<String, String>>,
        partial: Boolean = false,
    ): RecordsEngine.Reply? {
        val words = ResultQuestion.unapplied(query, tabular.subjectNames).filterNot { w ->
            // The caveat names its own condition; it says nothing about "last year".
            partial && !ResultQuestion.narrows(w) ||
            // "Top 5", "8.5 SGPA": the template read the number itself.
            template in NUMBERED && w.toDoubleOrNull() != null || template == "exam_attendance" && w == "not" ||
                // The whole ranking is shown, so the second and the third are in it.
                template in RANKINGS && w in ORDINALS
        }
        if (words.isEmpty()) {
            if (partial || !ResultQuestion.tangled(query, tabular.subjectNames)) return null
            trace += "constraint_guard" to "$template held back: the subject named was not applied"
            return RecordsEngine.Reply(
                "I can't work out that combination from the results tables. Ask about one subject or one condition at " +
                    "a time, for example how many students failed a subject code.",
                refused = true,
            )
        }
        // These two answer whatever nothing else claimed, so a word they cannot
        // place means the question was not about the results at all.
        if (template == "student_count" || template == "semester_overview") {
            trace += "constraint_guard" to "$template held back: not about the results"
            return RecordsEngine.Reply("")
        }
        return held(template, words, query, trace)
    }

    private fun held(
        template: String,
        words: List<String>,
        query: String,
        trace: MutableList<Pair<String, String>>,
    ): RecordsEngine.Reply {
        trace += "constraint_guard" to "$template held back: a condition is not in the results tables"
        return RecordsEngine.Reply(
            "I can't narrow the results by \"${words.joinToString(" ") { w -> if (w.toDoubleOrNull() != null) before(query, w) + w else w }}\". The results tables hold one examination: each " +
                "student's result, SGPA and total marks, and a grade and credits for each subject code. A figure without " +
                "that condition would answer a different question.",
            refused = true,
        )
    }

    /** "semester 3" says what could not be applied; "3" does not. */
    private fun before(query: String, number: String): String =
        Regex("""([A-Za-z]+)\s+${Regex.escape(number)}\b""").find(query)?.let { it.groupValues[1].lowercase() + " " }.orEmpty()

    private fun runIntent(
        intent: TabularIntent.Intent,
        query: String,
        trace: MutableList<Pair<String, String>>,
    ): String = when (intent.kind) {
        "record_by_roll" -> {
            val roll = intent.params["roll"] ?: ""
            val s = tabular.studentByRoll(roll)
            trace += "debug_sql" to "studentByRoll(\"$roll\")"
            if (s == null) "No student found with roll number $roll." else
                tabular.renderStudent(s, tabular.subjectsFor(s.rollNo))
        }
        "name_search" -> {
            val hits = tabular.studentsByName(query)
            trace += "debug_sql" to "studentsByName(tokens)"
            when {
                hits.isEmpty() -> ""
                hits.size == 1 -> tabular.renderStudent(hits[0], tabular.subjectsFor(hits[0].rollNo))
                else -> buildString {
                    append("${hits.size} students match:\n")
                    hits.take(25).forEach {
                        append("- ${it.name ?: "?"} (${it.rollNo}): ${it.result}")
                        it.sgpa?.let { g -> append(", SGPA ${"%.2f".format(g)}") }
                        append('\n')
                    }
                }
            }
        }
        "below_sgpa" -> {
            val t = intent.params["threshold"]?.toDoubleOrNull() ?: 6.0
            val r = tabular.listBelowSgpa(t)
            trace += "debug_sql" to r.debugSql
            r.answer
        }
        // Reachable only through the intent cascade, because SqlTemplates
        // requires the word "sgpa" beside "average" and this branch does not.
        // Wired here as well as there so the intent stops being a dead end --
        // it had one for the whole life of the port.
        "average_sgpa" -> {
            val r = tabular.averageSgpa()
            trace += "debug_sql" to r.debugSql
            r.answer
        }
        "count_failures" -> {
            val r = tabular.subjectFailureCounts()
            trace += "debug_sql" to r.debugSql
            r.answer
        }
        // "dynamic_sql" is the backend's LLM text-to-SQL branch. There is no
        // offline equivalent, and a small on-device model writing SQL against
        // student records is a fabrication risk rather than a feature. Return
        // empty so the TABULAR->FACT fallback answers from documents instead.
        else -> ""
    }

    private companion object {
        val RANKINGS = setOf("subject_failure_counts", "subject_pass_rates")
        val ORDINALS = setOf("second", "third", "fourth", "fifth")
        val NUMBERED = setOf("toppers_by_sgpa", "bottom_by_sgpa", "students_with_sgpa")
    }
}
