package com.campusbrain.app

import com.campusbrain.app.data.Route
import com.campusbrain.app.jvm.JvmCorpus
import com.campusbrain.app.retrieval.ResultQuestion
import com.campusbrain.app.retrieval.RouteRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Figures over the results tables, asked the way students ask them.
 *
 * Each expected figure was worked out with SQL written apart from the app. The
 * first line of the answer has to hold it, because that is the line a student
 * reads as the answer.
 */
class ResultQuestionsTest {

    private fun ask(q: String) = JvmCorpus.router.answer(q)

    private fun check(vararg cases: Pair<String, String>) {
        val wrong = cases.filter { (q, want) ->
            val r = ask(q)
            r.route != Route.TABULAR || r.abstained || want !in r.answer.substringBefore('\n')
        }.map { (q, want) -> "$q: wanted \"$want\", got \"${ask(q).answer.substringBefore('\n')}\"" }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test fun `both ends of an SGPA range are applied`() = check(
        "How many students have an SGPA of at least 7 but less than 8?" to "142 students",
        "how many students have sgpa between 7 and 8" to "147 students",
        "how many are at 7 sgpa or above but less than 7.25" to "25 students",
        "how many students are above 7 but not above 8 in sgpa" to "146 students",
        "number of students whose SGPA is 6.5 or less" to "62 students",
    )

    /** Five students sit on 8.00 exactly, so the two are different figures. */
    @Test fun `above is not the same as at least`() = check(
        "how many students have sgpa above 8" to "84 students",
        "How many students got an SGPA of 8 or more?" to "89 students",
        "how many students scored exactly 8 sgpa" to "5 students",
    )

    @Test fun `a share names the group it is a share of`() = check(
        "what percentage of students scored above 8 sgpa" to "of the 334 who do, it is 25.1%",
        "pass percentage of BTCOC502" to "Of the 303 students who took BTCOC502 (Theory of Computation), 287 (94.7%) passed it",
        "what percentage of failed students failed exactly one subject" to "Of the 35 students who failed, 19 (54.3%)",
        "what percentage of students got EX in BTCOL506" to "158 (52.1%)",
    )

    @Test fun `averages, medians and extremes`() = check(
        "how many students have a higher sgpa than the average" to "187 students",
        "difference between highest and lowest sgpa" to "5.18 to 8.82",
        "median sgpa" to "7.50, across the 334 of 369",
        "what's the lowest sgpa anyone got" to "5.18",
        "average total marks of students who failed" to "363.97",
        "What is the average SGPA of students who took subject BTCOC501?" to "7.38",
    )

    @Test fun `the number of subjects failed can be bounded both ways`() = check(
        "how many students failed exactly two subjects" to "4 students",
        "how many students failed only one subject" to "19 students",
        "How many students are stuck in three or more subjects?" to "12 students",
        "how many students have between 2 and 4 backlogs" to "14 students",
        "how many students failed at least 2 but not more than 3 subjects" to "9 students",
        "what percentage of students failed at least one subject" to "Of the 369 students, 35 (9.5%)",
        "how many students did not fail anything" to "334 of 369",
        "who failed in all subjects" to "No students",
        "What is the maximum number of subjects failed by any single student?" to "is 5",
    )

    @Test fun `questions whose answer is a subject`() = check(
        "Leaving out audit courses, which subject had nobody failing?" to "BTAIOE505C",
        "which subject has the fewest failures" to "BTAIOE505C",
        "In which subject were the most EX grades given, and how many?" to "BTCOL506 (DBMS and Software Engineering Lab) has the most EX grades: 158",
        "which subjects had more than 10 failures" to "2 of the 14",
        "how many subjects had failures" to "13 of the 14",
    )

    @Test fun `one subject, by code or by name`() = check(
        "How many students failed in BTCOC502?" to "16 students",
        "how many students failed in theory of computation" to "16 students",
        "how many people flunked Software Engineering" to "11 students",
        "how many students failed both BTCOC501 and BTCOC502" to "7 students",
        "how many students failed BTCOC501 but passed BTCOC502" to "3 students",
        "how many students passed BTCOC501 with AA" to "14 students",
        "how many students failed BTCOC999" to "no subject with the code BTCOC999",
    )

    @Test fun `grades are counted as entries or as students, whichever was asked`() = check(
        "how many AA grades were given in total" to "136 times",
        "how many students got an AA grade" to "120 students",
        "how many students did not get any EX" to "161 students",
        "how many students got AB or better in BTCOC502" to "17 students",
        "Apart from audit entries, which grade was given most often and how many times?" to "is BC, given 364 times",
        "Which grades count as failing?" to "FF is the only failing grade",
    )

    @Test fun `credits and subjects`() = check(
        "how many credits does BTCOC502 carry" to "4 credits",
        "How many distinct subjects are there?" to "16 subjects",
        "which subjects have 4 credits" to "6 subjects",
        "how many subjects does each student take" to "8 subjects",
    )

    /** The unfiltered figure is never the answer to a question that filters. */
    @Test fun `a condition the results do not hold is declined`() {
        val answered = listOf(
            "how many girls failed", "how many students failed last year", "how many students from pune passed",
            "how many students failed in semester 3", "how many students named shinde failed",
            "how many students failed physics", "pass percentage of girls",
            "which subject had the most failures among girls", "how many mechanical students passed",
            "What percentage of girls have SGPA above 7?", "how many students failed except in BTCOC502",
            "how many students failed exactly one of BTCOC501 and BTCOC502", "how many students failed twice in BTCOC502",
            "topper in theory of computation",
        ).filterNot { ask(it).abstained }
        assertEquals(emptyList<String>(), answered)
    }

    /** A stray word that narrows nothing does not cost the answer. */
    @Test fun `chatter and typing slips are still answered`() = check(
        "can u quickly tell me how many students failed bro" to "35 students",
        "how many studens faield more than two subjcts" to "12 students",
        "Average SGPA of the students who passed, to two decimals" to "7.34",
        "is the pass rate good or bad" to "90.5%",
    )

    @Test fun `questions about rules are left to the documents`() {
        for (q in listOf(
            "minimum marks to pass", "can a student fail 3 subjects", "who teaches BTCOC502",
            "how many books may a student borrow at one time", "what is the minimum cgpa",
            "how many marks for AA grade", "what is the rule for students who failed two subjects",
        )) assertNull(q, ResultQuestion.plan(q))
        assertNull(RouteRules.classify("who teaches BTCOC502"))
    }
}
