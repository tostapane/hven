// Hven's own notes, reminders and list items: one SQLite table in the app's private storage.
// Without a file name the table lives in memory, so tests never touch the user's data.
package io.github.tostapane.hven

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.LocalDateTime

// A saved row. Only reminders have a time (local, so it follows the phone's clock), only list items have a list.
class Saved(val id: Long, val text: String, val at: LocalDateTime?, val list: String?)

class Store(context: Context, file: String? = "hven.db") : SQLiteOpenHelper(context, file, null, 1) {
    // AUTOINCREMENT: the id of a deleted row is never given to a new one.
    override fun onCreate(db: SQLiteDatabase) = db.execSQL(
        "CREATE TABLE saved(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, text TEXT NOT NULL, at TEXT, list TEXT)"
    )

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit

    // Everything of one kind ("note", "reminder" or "list"): reminders by time, the rest oldest first.
    fun all(kind: String): List<Saved> =
        readableDatabase.rawQuery("SELECT id, text, at, list FROM saved WHERE kind = ? ORDER BY at, id", arrayOf(kind)).use {
            buildList {
                while (it.moveToNext()) {
                    add(Saved(it.getLong(0), it.getString(1), it.getString(2)?.let(LocalDateTime::parse), it.getString(3)))
                }
            }
        }

    // Returns the new row's id.
    fun add(kind: String, text: String, at: LocalDateTime? = null, list: String? = null): Long =
        writableDatabase.insertOrThrow("saved", null, ContentValues().apply {
            put("kind", kind)
            put("text", text)
            put("at", at?.toString())
            put("list", list)
        })

    fun delete(items: List<Saved>) {
        for (item in items) writableDatabase.delete("saved", "id = ?", arrayOf(item.id.toString()))
    }
}
