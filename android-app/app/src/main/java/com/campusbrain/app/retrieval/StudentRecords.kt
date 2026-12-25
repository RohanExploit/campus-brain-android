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

    override fun route(query: String): Pair<Route, String>? = RouteRules.classify(query)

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
        when (val resolved = SqlTemplates.resolve(query)) {
            is SqlTemplates.Resolution.Answered -> {
                val r = resolved.match.run(tabular)
                trace += "template" to r.template
                trace += "debug_sql" to r.debugSql
                answer = r.answer
            }
            is SqlTemplates.Resolution.Partial -> {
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
                answer = runIntent(intent, query, trace)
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
}
