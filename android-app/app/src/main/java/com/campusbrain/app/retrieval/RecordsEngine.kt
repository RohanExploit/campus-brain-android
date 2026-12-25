package com.campusbrain.app.retrieval

import com.campusbrain.app.data.BrainDb
import com.campusbrain.app.data.Route
import com.campusbrain.app.pack.OrgPack

/**
 * Reads an organization's tables. Deterministic SQL only: this is the half of
 * the app that is allowed to state a figure as fact.
 */
interface RecordsEngine {

    /**
     * @param text blank means "not my question", and the router falls back to
     *   the documents.
     * @param refused the question was understood and the table cannot answer
     *   it. Shown as an abstention, and never handed to the documents, which
     *   would answer something else.
     */
    class Reply(val text: String, val refused: Boolean = false)

    /** The route this question belongs to, or null for "no opinion". */
    fun route(query: String): Pair<Route, String>?

    /** A correction, when the question rests on something the records deny. */
    fun premise(query: String): String? = null

    fun answer(query: String, trace: MutableList<Pair<String, String>>): Reply

    /** An organization with documents and no tables. */
    object None : RecordsEngine {
        override fun route(query: String): Pair<Route, String>? = null
        override fun answer(query: String, trace: MutableList<Pair<String, String>>) = Reply("")
    }

    companion object {
        fun forPack(pack: OrgPack, db: BrainDb, tabular: TabularQueries): RecordsEngine =
            when (val r = pack.records) {
                is OrgPack.Records.StudentResults -> StudentRecords(tabular)
                is OrgPack.Records.Table -> TableRecords(db, r.spec, pack.scope)
                OrgPack.Records.None -> None
            }
    }
}
