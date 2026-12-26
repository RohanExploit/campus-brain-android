package com.campusbrain.app

import com.campusbrain.app.data.AnswerResult
import com.campusbrain.app.jvm.JvmCorpus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Every answer the college side gives today, pinned.
 *
 * The batteries ask whether an answer is good enough. This asks a narrower
 * question: is it the SAME answer as before the college rules started moving
 * into a pack? Good or bad does not matter here, and neither does taste. A
 * refactor that changes one of these has changed behaviour, whatever it was
 * meant to do.
 *
 * `answers.tsv` was first recorded from the code on `main` at 65940d4, before any
 * rule moved, and again in December 2026 when the evidence reader came in. Do not re-record it to make a refactor pass. Re-record it only
 * when an answer is MEANT to change, in the commit that changes it, and read
 * the diff of the two transcripts first.
 *
 * A question has two rows where two lines score all but the same and the last
 * decimals, which differ between processors, decide. Either is accepted. Add a
 * row only after reading both answers.
 *
 * Digests rather than text because the answers include student rows, and one
 * committed copy of those is enough. The full transcript is written to
 * `build/reports/jvm-battery/college-answers.txt` on every run, so a changed
 * answer can be read.
 */
class CollegeAnswersPinnedTest {

    private data class Pin(val route: String, val abstained: String, val answer: String, val evidence: String)

    @Test fun `no college answer has changed`() {
        // Keyword-only answers are different answers. Without the model there
        // is nothing to compare, and saying so beats a red build on a laptop
        // that never downloaded it.
        assumeTrue("needs the ONNX embedder: ${JvmCorpus.embedderFailure}", JvmCorpus.vectorArm)

        val questions = resource("college/questions.txt")!!.lines().filter { it.isNotEmpty() }
        val transcript = StringBuilder()
        val rows = StringBuilder()
        val now = LinkedHashMap<String, Pin>()
        for (q in questions) {
            val r = JvmCorpus.router.answer(q)
            val pin = Pin(r.route.name, r.abstained.toString(), digest(r.answer), digest(evidence(r)))
            now[q] = pin
            rows.append(listOf(pin.route, pin.abstained, pin.answer, pin.evidence, q).joinToString("\t")).append('\n')
            transcript.append("### ").append(q).append('\n')
                .append(r.route).append(" abstained=").append(r.abstained).append('\n')
                .append(r.answer).append('\n').append(evidence(r)).append("\n\n")
        }
        val out = File("build/reports/jvm-battery").apply { mkdirs() }
        File(out, "college-answers.txt").writeText(transcript.toString())
        File(out, "college-answers.tsv").writeText(rows.toString())

        val pinned = resource("college/answers.tsv")
        assertTrue("answers.tsv is missing; the recorded run is in ${out.absolutePath}", pinned != null)
        val before = pinned!!.lines().filter { it.isNotEmpty() }.map { line ->
            val c = line.split("\t", limit = 5)
            c[4] to Pin(c[0], c[1], c[2], c[3])
        }.groupBy({ it.first }, { it.second })
        assertEquals("the question list and the recorded answers differ", questions.toSet(), before.keys)
        val changed = questions.filter { now[it] !in before.getValue(it) }
        println("COLLEGE ANSWERS: ${questions.size - changed.size}/${questions.size} unchanged")
        assertTrue(
            "${changed.size} of ${questions.size} college answers changed:\n" +
                changed.joinToString("\n") { "  \"$it\"\n    was ${before[it]}\n    now ${now[it]}" },
            changed.isEmpty(),
        )
    }

    /** What the answer rests on: citations, passages, and which rule fired. */
    private fun evidence(r: AnswerResult): String = buildString {
        r.sources.forEach { append("S ").append(it.docId).append(" | ").append(it.section).append('\n') }
        r.passages.forEach { append("P ").append(it.first).append(" | ").append(it.second).append('\n') }
        r.trace.forEach { (k, v) ->
            // The cosine is printed to two decimals and differs in the last bit
            // between processors. The route it produced is pinned separately.
            append("T ").append(k).append(" = ").append(v.replace(COSINE, "cosine").replace(SURENESS, "")).append('\n')
        }
    }

    private fun digest(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }

    private fun resource(path: String): String? =
        javaClass.classLoader!!.getResourceAsStream(path)?.bufferedReader()?.use { it.readText() }

    private companion object {
        val SURENESS = Regex(""" \(\d\.\d\d\)$""")
        val COSINE = Regex("""cosine -?[\d.]+ vs -?[\d.]+""")
    }
}
