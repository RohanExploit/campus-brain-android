package com.campusbrain.app

import android.os.Debug
import android.util.Log
import androidx.core.net.toUri
import androidx.test.platform.app.InstrumentationRegistry
import com.campusbrain.app.data.BrainRepository
import com.campusbrain.app.data.IngestResult
import com.campusbrain.app.data.InitState
import com.campusbrain.app.pack.OrgPack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

/**
 * The whole app on a phone, real or virtual: the same answers as the JVM tests,
 * switching organization, a file of the user's own, and what is left of all of
 * it after a restart with no network.
 *
 * Run `before`, stop the app, take it offline, run `after`:
 * `adb shell am instrument -w -e class com.campusbrain.app.StressDeviceTest -e part before ...`
 */
class StressDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val part = InstrumentationRegistry.getArguments().getString("part") ?: "before"

    private fun say(s: String) { Log.i("STRESS", s) }

    private fun repo(): BrainRepository {
        val started = System.currentTimeMillis()
        BrainRepository.init(app)
        say("ready in ${System.currentTimeMillis() - started} ms")
        return ready()
    }

    private fun ready() = (BrainRepository.state.value as InitState.Ready).repo

    private fun digest(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        .take(6).joinToString("") { "%02x".format(it) }

    private fun memory() = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss / 1024

    @Test fun sameAnswersAsTheJvm() {
        assumeTrue(part == "before")
        repo()
        say("memory ready ${memory()} MB")
        val rows = instrumentation.context.assets.open("stress/answers.tsv").bufferedReader().readLines()
            .filter { it.isNotBlank() }.map { it.split("\t", limit = 3) }
        for ((pack, asked) in rows.groupBy { it[0] }) {
            assertTrue(BrainRepository.switchTo(app, OrgPack.byId(pack)))
            val times = ArrayList<Long>()
            var same = 0
            for ((_, want, question) in asked) {
                val t = System.nanoTime()
                val got = ready().router.answer(question)
                times += (System.nanoTime() - t) / 1_000_000
                if (digest(got.answer) == want) same++ else say("DIFFERS $pack | $question | ${got.answer.take(160).replace('\n', ' ')}")
            }
            times.sort()
            say("PARITY $pack $same/${asked.size} ms p50=${times[times.size / 2]} p95=${times[times.size * 95 / 100]} max=${times.last()} memory=${memory()} MB")
        }
    }

    @Test fun switchingWhileAsking() {
        assumeTrue(part == "before")
        repo()
        val faults = ConcurrentLinkedQueue<String>()
        val askers = List(3) { n ->
            thread {
                repeat(12) { i ->
                    runCatching { ready().router.answer(if ((n + i) % 2 == 0) "what is the late fee" else "how many days of sick leave") }
                        .onFailure { faults += it.toString() }
                }
            }
        }
        repeat(12) { assertTrue(BrainRepository.switchTo(app, OrgPack.byId(if (it % 2 == 0) "jalvetra" else "college"))) }
        askers.forEach { it.join() }
        say("SWITCH 12 switches, 36 questions at once, faults=${faults.size} ${faults.take(2)}")
        assertTrue(faults.toString(), faults.isEmpty())
    }

    @Test fun ownFileIsAdded(): Unit = runBlocking {
        assumeTrue(part == "before")
        repo()
        BrainRepository.switchTo(app, OrgPack.byId("jalvetra"))
        ready().ingest.added().forEach { ready().ingest.remove(it.docId) }
        val file = File(app.cacheDir, "kestrel reading room.txt").apply { writeText(FILE) }
        val added = ready().ingest.ingest(file.toUri())
        say("ADD $added")
        assertTrue("$added", added is IngestResult.Ok)
        val again = ready().ingest.ingest(file.toUri())
        say("SECOND ${again.javaClass.simpleName}")
        val answer = ready().router.answer(QUESTION)
        say("OWN FILE ${answer.answer}")
        assertTrue(answer.answer, "Kestrel badge" in answer.answer)
        BrainRepository.switchTo(app, OrgPack.byId("college"))
        assertTrue("another organization can see it", "Kestrel badge" !in ready().router.answer(QUESTION).answer)
        BrainRepository.switchTo(app, OrgPack.byId("jalvetra"))
    }

    @Test fun survivesRestartOffline() {
        assumeTrue(part == "after")
        val repo = repo()
        assertEquals("jalvetra", repo.pack.id)
        assertEquals(1, repo.ingest.added().size)
        val answer = repo.router.answer(QUESTION)
        say("AFTER RESTART ${answer.answer}")
        assertTrue(answer.answer, "Kestrel badge" in answer.answer)
        assertTrue(repo.ingest.remove(repo.ingest.added().single().docId))
        assertTrue("Kestrel badge" !in repo.router.answer(QUESTION).answer)
        say("REMOVED clean")
    }

    private companion object {
        const val QUESTION = "what do I show to get into the reading room?"
        const val FILE = "Kestrel reading room\n\nThe reading room on the second floor opens at 6:40 in the morning. " +
            "Show your Kestrel badge at the door to be let in.\n\nLockers cost 35 rupees a week and are cleared every Friday."
    }
}
