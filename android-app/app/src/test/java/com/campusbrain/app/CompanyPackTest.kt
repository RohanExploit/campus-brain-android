package com.campusbrain.app

import com.campusbrain.app.data.AnswerResult
import com.campusbrain.app.data.Route
import com.campusbrain.app.jvm.JvmCorpus
import com.campusbrain.app.jvm.JvmPack
import com.campusbrain.app.pack.OrgPack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The second organization, through the same engine as the first.
 *
 * Jalvetra Pumps is invented. What is being tested is that a company the code
 * has never heard of gets cited answers from its documents, exact figures from
 * its table, and a refusal where it should get one, with nothing but a pack.
 */
class CompanyPackTest {

    private data class Asked(val kind: String, val q: String, val expect: String, val r: AnswerResult) {
        /** `&` means all of them. `abstain` means it must say it does not know. */
        val ok: Boolean = if (expect == "abstain") r.abstained
        else !r.abstained && expect.split("&").all { r.answer.contains(it, ignoreCase = true) } &&
            (kind != "table" || r.route == Route.TABULAR)
    }

    @Test fun `fifty company questions`() {
        val asked = questions.map { (kind, q, expect) -> Asked(kind, q, expect, router.answer(q)) }
        val out = StringBuilder()
        asked.forEach { a ->
            out.append(if (a.ok) "PASS " else "MISS ").append('[').append(a.kind).append("] ").append(a.q)
                .append("\n  want: ").append(a.expect)
                .append("\n  got (").append(a.r.route).append(if (a.r.abstained) ", abstained): " else "): ")
                .append(a.r.answer.replace("\n", "\n       ")).append('\n')
        }
        val passed = asked.count { it.ok }
        out.append("SCOREBOARD COMPANY: $passed/${asked.size}")
        asked.groupBy { it.kind }.forEach { (k, v) -> out.append("  $k ${v.count { it.ok }}/${v.size}") }
        File("build/reports/jvm-battery").apply { mkdirs() }.resolve("company-answers.txt")
            .writeText(out.append(" (${JvmCorpus.armLabel})\n").toString())
        println(out)

        assertEquals(50, asked.size)
        if (JvmCorpus.vectorArm) assertTrue("only $passed of 50\n$out", passed >= FLOOR)
        // A figure from the table does not depend on the model, so it gets no
        // slack. One refusal does: "share price of the company" finds the
        // sentence about price lists that may not be shared, and nothing but
        // meaning tells those apart.
        val wrong = asked.filter { it.kind == "table" && !it.ok }
        assertTrue("table misses: ${wrong.map { it.q to it.r.answer }}", wrong.isEmpty())
        assertTrue("$out", asked.count { it.kind == "refuse" && !it.ok } <= 1)
    }

    @Test fun `every suggestion on the Ask screen has an answer`() {
        for (pack in OrgPack.all) {
            val r = if (pack.id == OrgPack.COLLEGE_ID) JvmCorpus.router else router
            pack.ui.suggestions.forEach { s ->
                assertFalse("${pack.id}: ${s.question}", r.answer(s.question).abstained)
            }
        }
    }

    @Test fun `a figure is never given for a word the table does not know`() {
        listOf(
            "how many Zorba pumps are in stock",
            "how many blue Dhara 100 pumps are in stock",
            "how much stock of Dhara 100 is reserved",
            "how many Dhara 100 pumps are in stock in Pune",
            "which employees have the most stock",
        ).forEach { q ->
            val r = router.answer(q)
            assertTrue("$q -> ${r.answer}", r.abstained || r.route != Route.TABULAR)
        }
    }

    @Test fun `one organization's answers never name the other`() {
        // Not the questions meant to be refused: a refusal repeats their words.
        val said = questions.filter { it[0] != "refuse" }.map { (_, q, _) -> router.answer(q).answer.lowercase() }
        listOf("college", "student", "campus", "sgpa", "semester").forEach { word ->
            assertTrue(word, said.none { word in it })
        }
    }

    private companion object {
        /** 49 when this was set; the plan asked for 40 of 50. */
        const val FLOOR = 47

        val router by lazy { JvmPack.router(OrgPack.byId("jalvetra")) }

        val questions: List<List<String>> by lazy {
            CompanyPackTest::class.java.classLoader!!.getResourceAsStream("company/questions.tsv")!!
                .bufferedReader().readLines().filter { it.isNotBlank() }.map { it.split("\t") }
        }
    }
}
