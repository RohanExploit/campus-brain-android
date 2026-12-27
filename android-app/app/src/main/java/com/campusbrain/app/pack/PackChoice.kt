package com.campusbrain.app.pack

import android.content.Context

/**
 * Which organization this phone answers for.
 *
 * One string in its own preferences file. Not in `user_corpus.db`: that file
 * belongs to one organization, and this is the choice between them.
 */
object PackChoice {
    private const val FILE = "org_pack"
    private const val KEY = "id"

    /** The college until somebody chooses otherwise, which is the app as it was. */
    fun current(context: Context): OrgPack = OrgPack.byId(
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)
    )

    /** Written before returning: an app closed a moment later has to open on the same organization. */
    @android.annotation.SuppressLint("ApplySharedPref")
    fun remember(context: Context, pack: OrgPack) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, pack.id).commit()
    }
}
