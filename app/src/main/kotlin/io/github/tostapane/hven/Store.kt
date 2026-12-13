// Hven's own SQLite database in the app's private storage: notes, reminders and list items in one table, memories in
// another. Tests never open it: the simulation has its own storage with the same rules (SimulatedStorage.kt).
package io.github.tostapane.hven

import android.content.ContentValues
import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime

private const val UNCHANGED = "id = ? AND key = ? AND value = ? AND modified = ?"

// What shared code can catch when SQLite fails.
private inline fun <T> stored(work: () -> T): T = try {
    work()
} catch (e: SQLException) {
    throw StorageException(e)
}

// file: null keeps everything in memory, to check this code without the user's data (debug builds, ParityCheck.kt).
class Store(context: Context, file: String? = "hven.db") : SQLiteOpenHelper(context, file, null, 4), Storage, Memories {
    // AUTOINCREMENT: the id of a deleted row is never given to a new one.
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE saved(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, text TEXT NOT NULL, at TEXT, list TEXT, days TEXT, moment TEXT)")
        createMemory(db)
    }

    // match_key: the key as memoryKey writes it, so one kind can't have the same key twice.
    private fun createMemory(db: SQLiteDatabase) = db.execSQL(
        "CREATE TABLE memory(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, key TEXT NOT NULL, match_key TEXT NOT NULL, " +
            "value TEXT NOT NULL, modified INTEGER NOT NULL, link TEXT, UNIQUE(kind, match_key))"
    )

    // Version 2 added repeating reminders and exact moments, version 3 memories, version 4 their link to a contact.
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) {
            db.execSQL("ALTER TABLE saved ADD COLUMN days TEXT")
            db.execSQL("ALTER TABLE saved ADD COLUMN moment TEXT")
        }
        if (old < 3) createMemory(db) else db.execSQL("ALTER TABLE memory ADD COLUMN link TEXT")
    }

    // Everything of one kind ("note", "reminder" or "list"), oldest first.
    override fun all(kind: String): List<Saved> = stored {
        readableDatabase.rawQuery("SELECT id, text, at, list, days, moment FROM saved WHERE kind = ? ORDER BY id", arrayOf(kind)).use {
            buildList {
                while (it.moveToNext()) {
                    val days = it.getString(4)?.split(',')?.map { day -> DayOfWeek.of(day.toInt()) }.orEmpty().toSet()
                    add(Saved(it.getLong(0), it.getString(1), it.getString(2)?.let(LocalDateTime::parse), it.getString(3), days,
                        it.getString(5)?.let(Instant::parse)))
                }
            }
        }
    }

    // Returns the item with its new id.
    override fun add(kind: String, item: Saved): Saved = stored {
        item.copy(id = writableDatabase.insertOrThrow("saved", null, values(item).apply {
            put("kind", kind)
            put("list", item.list)
        }))
    }

    // Changes an item, or deletes it if new is null, only if it is still as it was read. False if it isn't. One SQL
    // statement, because an edit and a ringing reminder can meet here from different threads.
    override fun replace(old: Saved, new: Saved?): Boolean = stored {
        val same = "id = ? AND text = ? AND ifnull(at, '') = ? AND ifnull(days, '') = ? AND ifnull(moment, '') = ?"
        val row = arrayOf(old.id.toString(), old.text, old.at?.toString().orEmpty(), dayNumbers(old.days), old.moment?.toString().orEmpty())
        val changed = if (new == null) writableDatabase.delete("saved", same, row)
            else writableDatabase.update("saved", values(new), same, row)
        changed == 1
    }

    private fun values(item: Saved) = ContentValues().apply {
        put("text", item.text)
        put("at", item.at?.toString())
        put("days", dayNumbers(item.days).ifEmpty { null })
        put("moment", item.moment?.toString())
    }

    // As ISO numbers, e.g. "1,5" for Monday and Friday.
    private fun dayNumbers(days: Set<DayOfWeek>) = days.joinToString(",") { it.value.toString() }

    override fun delete(items: List<Saved>) = stored {
        for (item in items) writableDatabase.delete("saved", "id = ?", arrayOf(item.id.toString()))
    }

    override fun memories(): List<Memory> = stored {
        readableDatabase.rawQuery("SELECT id, kind, key, value, modified, link FROM memory ORDER BY id", null).use {
            buildList {
                while (it.moveToNext()) add(Memory(it.getLong(0), it.getString(1), it.getString(2), it.getString(3), it.getLong(4), it.getString(5)))
            }
        }
    }

    // Adds a memory if old is null and its key is free. Otherwise replaces old, if it is still as it was read.
    override fun save(old: Memory?, new: Memory): Boolean = stored {
        val row = ContentValues().apply {
            put("kind", new.kind)
            put("key", new.key)
            put("match_key", memoryKey(new.key))
            put("value", new.value)
            put("link", new.link)
            put("modified", System.currentTimeMillis())
        }
        if (old == null) writableDatabase.insertWithOnConflict("memory", null, row, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            else writableDatabase.update("memory", row, UNCHANGED, unchanged(old)) == 1
    }

    // Deletes all of them, or none if one is no longer as it was read.
    override fun forget(items: List<Memory>): Boolean = stored {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val all = items.all { db.delete("memory", UNCHANGED, unchanged(it)) == 1 }
            if (all) db.setTransactionSuccessful()
            all
        } finally {
            db.endTransaction()
        }
    }

    private fun unchanged(memory: Memory) = arrayOf(memory.id.toString(), memory.key, memory.value, memory.modified.toString())
}
