package com.campusbrain.app.jvm

import com.campusbrain.app.data.BrainDb
import com.campusbrain.app.pack.OrgPack
import com.campusbrain.app.retrieval.FtsSearch
import com.campusbrain.app.retrieval.GraphTraverse
import com.campusbrain.app.retrieval.HybridSearch
import com.campusbrain.app.retrieval.LikeSearch
import com.campusbrain.app.retrieval.QueryRouter
import com.campusbrain.app.retrieval.RecordsEngine
import com.campusbrain.app.retrieval.RoutePrototypes
import com.campusbrain.app.retrieval.TabularQueries
import com.campusbrain.app.retrieval.VectorSearch
import java.io.File

/**
 * Any pack's whole answer path in a desktop JVM, wired the way
 * `BrainRepository` wires it. [JvmCorpus] stays as it was, so the college
 * batteries keep running exactly the stack they were measured on.
 */
object JvmPack {
    fun router(pack: OrgPack): QueryRouter {
        val db = db(pack)
        val embedder = JvmCorpus.embedder
        val vectors = VectorSearch(db)
        val tabular = TabularQueries(db)
        if (embedder?.isReady == true) vectors.warm()
        return QueryRouter(
            db,
            HybridSearch(db, FtsSearch(db), LikeSearch(db), vectors, embedder, userArms = null),
            tabular,
            GraphTraverse(db).also { it.warm() },
            if (embedder?.isReady == true && pack.meaningRoutes) RoutePrototypes.create(embedder) else null,
            cloud = null,
            pack = pack,
            records = RecordsEngine.forPack(pack, db, tabular),
        )
    }

    fun db(pack: OrgPack): BrainDb {
        val source = requireNotNull(JvmCorpus.locate(pack.corpusAsset)) { "${pack.corpusAsset} not found" }
        val work = File.createTempFile("jvm-${pack.id}", ".db").apply { deleteOnExit() }
        source.copyTo(work, overwrite = true)
        return BrainDb.openWith(JdbcSQLiteDriver(), work.absolutePath, "jvm test copy")
    }
}
