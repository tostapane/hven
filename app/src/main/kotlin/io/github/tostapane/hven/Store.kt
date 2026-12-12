// Hven's own notes, reminders and list items: one SQLite table in the app's private storage.
// Without a file name the table lives in memory, so tests never touch the user's data.
package io.github.tostapane.hven

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime

// A saved row. Only list items have a list. A reminder has either a local time (at), which follows the phone's clock,
// or the exact moment for "in 90 minutes". With days it repeats, and at is the next time.
data class Saved(
    val id: Long, val text: String, val at: LocalDateTime? = null, val list: String? = null, val days: Set<DayOfWeek> = emptySet(),
    val moment: Instant? = null,
)

class Store(context: Context, file: String? = "hven.db") : SQLiteOpenHelper(context, file, null, 2) {
    // AUTOINCREMENT: the id of a deleted row is never given to a new one.
    override fun onCreate(db: SQLiteDatabase) = db.execSQL(
        "CREATE TABLE saved(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, text TEXT NOT NULL, at TEXT, list TEXT, days TEXT, moment TEXT)"
    )

    // Version 2 added repeating reminders and exact moments.
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        db.execSQL("ALTER TABLE saved ADD COLUMN days TEXT")
        db.execSQL("ALTER TABLE saved ADD COLUMN moment TEXT")
    }

    // Everything of one kind ("note", "reminder" or "list"), oldest first.
    fun all(kind: String): List<Saved> =
        readableDatabase.rawQuery("SELECT id, text, at, list, days, moment FROM saved WHERE kind = ? ORDER BY id", arrayOf(kind)).use {
            buildList {
                while (it.moveToNext()) {
                    val days = it.getString(4)?.split(',')?.map { day -> DayOfWeek.of(day.toInt()) }.orEmpty().toSet()
                    add(Saved(it.getLong(0), it.getString(1), it.getString(2)?.let(LocalDateTime::parse), it.getString(3), days,
                        it.getString(5)?.let(Instant::parse)))
                }
            }
        }

    // Returns the item with its new id.
    fun add(kind: String, item: Saved): Saved =
        item.copy(id = writableDatabase.insertOrThrow("saved", null, values(item).apply {
            put("kind", kind)
            put("list", item.list)
        }))

    // Changes an item, or deletes it if new is null, only if it is still as it was read. False if it isn't. One SQL
    // statement, because an edit and a ringing reminder can meet here from different threads.
    fun replace(old: Saved, new: Saved?): Boolean {
        val same = "id = ? AND text = ? AND ifnull(at, '') = ? AND ifnull(days, '') = ? AND ifnull(moment, '') = ?"
        val row = arrayOf(old.id.toString(), old.text, old.at?.toString().orEmpty(), dayNumbers(old.days), old.moment?.toString().orEmpty())
        val changed = if (new == null) writableDatabase.delete("saved", same, row)
            else writableDatabase.update("saved", values(new), same, row)
        return changed == 1
    }

    private fun values(item: Saved) = ContentValues().apply {
        put("text", item.text)
        put("at", item.at?.toString())
        put("days", dayNumbers(item.days).ifEmpty { null })
        put("moment", item.moment?.toString())
    }

    // As ISO numbers, e.g. "1,5" for Monday and Friday.
    private fun dayNumbers(days: Set<DayOfWeek>) = days.joinToString(",") { it.value.toString() }

    fun delete(items: List<Saved>) {
        for (item in items) writableDatabase.delete("saved", "id = ?", arrayOf(item.id.toString()))
    }
}
