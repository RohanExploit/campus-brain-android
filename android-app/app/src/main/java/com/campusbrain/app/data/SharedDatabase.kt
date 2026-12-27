package com.campusbrain.app.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_CREATE
import androidx.sqlite.driver.bundled.SQLITE_OPEN_FULLMUTEX
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE

/**
 * The bundled SQLite, opened so that a connection can be used from more than
 * one thread. Every database in the app opens through this.
 *
 * Each store here keeps one connection and queries it from `Dispatchers.IO`,
 * which is a pool: two screens asking at once means two threads inside the same
 * connection. The bundled library is compiled with `THREADSAFE=2`, where that
 * is not allowed unless the connection is opened with `FULLMUTEX`. Without it
 * the app died with a SIGSEGV on most cold starts of a virtual phone, because
 * the header counts the documents twice at launch.
 */
object SharedDatabase : SQLiteDriver {
    override fun open(fileName: String): SQLiteConnection = BundledSQLiteDriver().open(
        fileName, SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE or SQLITE_OPEN_FULLMUTEX,
    )
}
