package com.campusbrain.app

import com.campusbrain.app.jvm.JvmCorpus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The college's Attendance Policy says 75%. The first question the app suggests
 * asks for exactly that, and used to be answered with how much condonation can
 * add. However it is worded, the answer is the policy's own sentence.
 */
class MinimumAttendanceTest {

    @Test
    fun everyWordingGetsThePolicy() {
        val wrong = WORDINGS.map { it to JvmCorpus.router.answer(it).answer }
            .filterNot { (_, a) -> a.contains("minimum of 75% attendance") }
        wrong.forEach { (q, a) -> println("MINIMUM ATTENDANCE MISS: $q\n  got: $a\n  trace ${JvmCorpus.router.answer(q).let { r -> r.route.name + " " + r.sources.map { it.docId } + r.trace }}") }
        assertTrue("$wrong", wrong.isEmpty())
    }

    /** The other direction: a question about the limit still gets the limit. */
    @Test
    fun theCondonationLimitIsStillAnswered() {
        assertEquals(
            "Condonation can raise counted attendance by at most 10 percentage points " +
                "and must be supported by documentation.",
            JvmCorpus.router.answer("how much can condonation raise my attendance").answer,
        )
    }

    private companion object {
        val WORDINGS = listOf(
            "What is the minimum attendance percentage?",
            "what is the minimum attendance percentage",
            "minimum attendance percentage",
            "minimum percentage of attendance",
            "minimum attendance percentage required",
            "What is the minimum percentage of attendance required?",
            "what percentage of attendance is required",
            "what percentage attendance do I need",
            "how much attendance percentage is needed",
            "what is the required attendance percentage",
            "minimum attendance",
            "how much attendance do I need",
        )
    }
}
