package com.campusbrain.app

import com.campusbrain.app.jvm.JvmCorpus
import com.campusbrain.app.jvm.JvmPack
import com.campusbrain.app.pack.OrgPack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** The pack format, and what has to be true of every pack in the build. */
class OrgPackTest {

    @Test fun `the college comes first and is the fallback`() {
        assertEquals(OrgPack.COLLEGE_ID, OrgPack.all.first().id)
        assertEquals(OrgPack.college, OrgPack.byId(null))
        assertEquals(OrgPack.college, OrgPack.byId("no such pack"))
    }

    @Test fun `no two organizations share a corpus or an import file`() {
        val packs = OrgPack.all
        assertTrue(packs.size >= 2)
        assertEquals(packs.size, packs.map { it.id }.toSet().size)
        // By file name, because that is what lands on the phone.
        assertEquals(packs.size, packs.map { it.corpusAsset.substringAfterLast('/') }.toSet().size)
        assertEquals(packs.size, packs.map { it.userCorpusFile }.toSet().size)
    }

    @Test fun `the college keeps the file names it has always had`() {
        // Renaming either would strand what is already on somebody's phone.
        assertEquals("brain.db", OrgPack.college.corpusAsset)
        assertEquals("user_corpus.db", OrgPack.college.userCorpusFile)
    }

    /**
     * The college's data, byte for byte. This is not a checksum to update: if
     * it fails, something wrote to the one file nothing is meant to write to.
     */
    @Test fun `the college corpus is untouched`() {
        val bytes = JvmCorpus.locate("brain.db")!!.readBytes()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("94c8164c12562c49b3563ff4f6b32c7624b31751757b541510fdae9b9276ff6d", sha)
    }

    @Test fun `every table a pack describes is really there`() {
        for (pack in OrgPack.all) {
            val spec = (pack.records as? OrgPack.Records.Table)?.spec ?: continue
            val db = JvmPack.db(pack)
            val columns = (spec.columns.map { it.sql } + spec.conditions.map { it.sql }).joinToString(", ")
            db.conn.prepare("SELECT $columns FROM ${spec.table} LIMIT 1").use {
                assertTrue("${pack.id}: ${spec.table} is empty", it.step())
            }
            assertNotNull(spec.itemColumn)
        }
    }

    @Test fun `a pack from a newer app is refused, not guessed at`() {
        val e = runCatching { OrgPack.parse("""{"format": 2, "id": "x"}""") }.exceptionOrNull()
        assertTrue("$e", e is IllegalArgumentException)
    }
}
