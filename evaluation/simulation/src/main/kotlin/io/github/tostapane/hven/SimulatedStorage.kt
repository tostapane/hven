// Notes, reminders, lists and memories in memory, with the rules of the phone's database (Store.kt): an id is never given
// twice, a change needs the record as it was read, and a memory's key is unique within its kind.
package io.github.tostapane.hven

class SimulatedStorage : Storage, Memories {
    private class Row(val kind: String, val item: Saved)

    private var rows = emptyList<Row>()
    private var lastId = 0L
    private var memories = emptyList<Memory>()
    private var lastMemory = 0L
    private var clock = 0L // counts the changes, so the newest memory is always clear

    override fun all(kind: String) = rows.filter { it.kind == kind }.map { it.item }

    override fun add(kind: String, item: Saved): Saved {
        val new = item.copy(id = ++lastId)
        rows += Row(kind, new)
        return new
    }

    override fun replace(old: Saved, new: Saved?): Boolean {
        if (rows.none { it.item == old }) return false
        rows = if (new == null) rows.filter { it.item != old }
            else rows.map { if (it.item == old) Row(it.kind, new.copy(id = old.id, list = old.list)) else it }
        return true
    }

    override fun delete(items: List<Saved>) {
        val ids = items.map { it.id }
        rows = rows.filter { it.item.id !in ids }
    }

    override fun memories() = memories

    override fun save(old: Memory?, new: Memory): Boolean {
        val taken = memories.any { it.kind == new.kind && memoryKey(it.key) == memoryKey(new.key) && it.id != old?.id }
        if (old == null) {
            val id = ++lastMemory // SQLite uses up an id even if the key is taken
            if (taken) return false
            memories += new.copy(id = id, modified = ++clock)
            return true
        }
        if (old !in memories) return false
        if (taken) throw StorageException()
        memories = memories.map { if (it == old) new.copy(id = old.id, modified = ++clock) else it }
        return true
    }

    override fun forget(items: List<Memory>): Boolean {
        if (!memories.containsAll(items)) return false
        memories = memories - items.toSet()
        return true
    }
}
