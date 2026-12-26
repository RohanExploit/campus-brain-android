package com.campusbrain.app.retrieval

import com.campusbrain.app.pack.OrgPack

/**
 * Refuses student-record questions that are about somebody else's institution.
 *
 * The tabular store holds one college's students and nothing else, but the
 * templates in [SqlTemplates] match on keywords alone. "How many students
 * failed at IIT Bombay" therefore matched `result_count` and answered **35**
 * — this college's figure, presented as IIT Bombay's, with a TABULAR badge and
 * no hedge. An adversarial battery caught it; it is the most dangerous class of
 * error the app can make, because the answer looks exactly like a right one.
 *
 * The gate deliberately applies only to the TABULAR route. A FACT question that
 * mentions Oxford is perfectly answerable — the corpus contains research papers
 * that cite other institutions — but a *student record* question about another
 * institution is unanswerable by construction, not merely unanswered.
 *
 * This is the college's gate. The rule itself is [Scope], and the names are in
 * the college pack.
 */
object ScopeGate {
    private val scope: Scope get() = OrgPack.college.scope

    /** What was named, or null when the question is about this college. */
    fun foreignInstitution(rawQuery: String): String? = scope.foreign(rawQuery)

    fun refusal(institution: String): String = scope.refusal(institution)
}

/**
 * Whose records these are, and what a question about somebody else's looks
 * like. The names come from the pack.
 */
class Scope(
    /**
     * Names for *us*. Naming one settles the question: in the college pack
     * these are the college (136 mentions in the shipped bundle) and the
     * university it is affiliated to (65).
     */
    private val own: List<String>,
    otherNames: List<String>,
    otherKinds: List<String>,
    private val refusalText: String,
) {
    /**
     * Institutions distinctive enough that a bare mention settles the question.
     * Word-boundary matched, so "mit" cannot fire inside "admit" or "submit" —
     * a plain `contains` here would refuse half the admissions questions in the
     * corpus.
     */
    private val named: Regex? = otherNames.takeIf { it.isNotEmpty() }
        ?.let { Regex("\\b(" + it.joinToString("|") + ")\\b", RegexOption.IGNORE_CASE) }

    /**
     * A named institution in the general case: some capitalised words followed
     * by an institution noun. Runs against the raw query, not the lowercased
     * one, because capitalisation is the only signal that "Pune University" is
     * a name while "the university" is not.
     */
    private val qualified: Regex? = otherKinds.takeIf { it.isNotEmpty() }?.let {
        Regex(
            "\\b([A-Z][A-Za-z.&]*(?:\\s+[A-Z][A-Za-z.&]*){0,4})\\s+" +
                "(" + it.joinToString("|") + ")\\b",
        )
    }

    /** Is [word] part of one of our own names? */
    fun isOwn(word: String): Boolean = own.any { it.split(' ').contains(word) }

    /** What was named, or null when the question is about this organization. */
    fun foreign(rawQuery: String): String? {
        val q = rawQuery.lowercase()
        if (own.any { q.contains(it) }) return null

        named?.find(rawQuery)?.let { return it.value.uppercase() }

        qualified?.find(rawQuery)?.let { m ->
            val name = m.value.trim()
            // "Technological University" on its own is how the college corpus
            // refers to the parent body; only a *qualified* name is foreign.
            if (own.any { name.lowercase().contains(it) }) return null
            if (m.groupValues[1].split(Regex("\\s+")).all { it.length <= 3 }) return null
            return name
        }
        return null
    }

    /**
     * The refusal text. Names the institution back so the reader can see the
     * app understood the question and is declining on scope, not failing to
     * parse — an unexplained "I don't know" reads as breakage.
     */
    fun refusal(name: String): String = refusalText.replace("{name}", name)
}
