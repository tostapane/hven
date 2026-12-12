// The file tools: find_files searches the folders the user shared by file name, read_file reads
// the start of a found text file, open_file and share_file hand a found file to another app. Folders are shared through Android's folder picker.
// The file list is kept in memory: built in the background, walked again when a search finds nothing
// and the list is over a minute old.
package io.github.tostapane.hven

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs

private const val MAX_RESULTS = 5
private const val WALK_AGAIN_AFTER_MS = 60_000L // a search that finds nothing walks again if the list is older
internal const val READ_LIMIT = 2000 // characters, about 500 tokens: ~12 s of prompt reading on the M35
private val TEXT_EXTENSIONS = setOf("txt", "md")

// Call find() and read() from one thread only (the model thread).
class Files(private val context: Context) {
    private class Entry(val uri: Uri, val name: FileName, val folder: String)
    private class Child(val id: String, val name: String, val mime: String)

    // Every file find() has shown in this chat; read_file id N is found[N - 1].
    private val found = mutableListOf<Entry>()

    // Walks the folders, one walk at a time: a search that needs the list waits for a walk in progress.
    private val walker = Executors.newSingleThreadExecutor()
    @Volatile private var index: List<Entry>? = null
    @Volatile private var walkedAt = 0L

    // Walks the shared folders again in the background: at launch and when the folders change.
    fun refresh() = walker.execute { runCatching { walk() } }

    fun close() = walker.shutdown()

    // The folders shared with Hven. Android keeps the grants across restarts.
    fun folders(): List<Uri> =
        context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }

    fun addFolder(tree: Uri) {
        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        refresh()
    }

    fun removeFolder(tree: Uri) {
        context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        refresh()
    }

    // New chat: the old ids mean nothing anymore.
    fun forget() = found.clear()

    // Checks the overnight fixture and ranks the missing-file query without allocating visible file IDs.
    fun benchmarkFixture(missing: String): JSONObject {
        val errors = mutableListOf<String>()
        val fixture = "Documents/hven-test/"
        try {
            val all = walker.submit(Callable { index ?: walk() }).get()
            if (all.none { it.folder == "${fixture}Personal/" && it.name.original == "Lucía CV.md" }) {
                errors += "Missing ${fixture}Personal/Lucía CV.md"
            }
            if (all.none { it.folder == "${fixture}Invoices/2026/" && it.name.original == "march-invoice.txt" }) {
                errors += "Missing ${fixture}Invoices/2026/march-invoice.txt"
            }
            if (missing.isBlank() || rank(missing, all) { it.name }.isNotEmpty()) {
                errors += "The missing-file query must return zero matches: $missing"
            }
        } catch (e: Exception) {
            errors += "Couldn't list the shared folders."
        }
        return JSONObject().put("ready", errors.isEmpty()).put("missing_filename", missing).put("errors", JSONArray(errors))
    }

    // The best matches, one per line, e.g. "3: march-invoice.txt (Documents/Invoices/)".
    // A name that matches only with typos ends in ", close match".
    fun find(query: String?): ToolResult.Finished {
        if (query.isNullOrBlank()) return ToolResult.Error("No file name to search for.")
        val trees = folders()
        if (trees.isEmpty()) return ToolResult.Error("No folders are shared with Hven yet: the user can add one with the Folders button.")
        val ranked = try {
            search(query, walkAgain = false).ifEmpty {
                if (System.currentTimeMillis() - walkedAt > WALK_AGAIN_AFTER_MS) search(query, walkAgain = true) else emptyList()
            }
        } catch (e: Exception) {
            return ToolResult.Error("Couldn't list the shared folders.")
        }
        if (ranked.isEmpty()) return ToolResult.Success("No file name matches \"$query\".")
        val lines = ranked.take(MAX_RESULTS).map { match ->
            found += match.item
            "${found.size}: ${match.item.name.original} (${match.item.folder})" + if (match.close) ", close match" else ""
        }
        val more = ranked.size - MAX_RESULTS
        return ToolResult.Success(lines.joinToString("\n") + if (more > 0) "\n$more more not shown." else "")
    }

    // Lets the app that opens the file read this one file only. No type means the file is gone.
    fun open(id: String): PhoneIntent {
        val entry = entry(id)
        val name = entry.name.original
        val type = runCatching { context.contentResolver.getType(entry.uri) }.getOrNull()
        requireNotNull(type) { "Couldn't find $name: it may have been moved or deleted." }
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(entry.uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return PhoneIntent(intent, "Opening $name.", details = "$name (${entry.folder})")
    }

    // Any file can be shared, whatever its type. Opening it once tells whether it is still there.
    fun share(id: String): PhoneIntent {
        val entry = entry(id)
        val name = entry.name.original
        val resolver = context.contentResolver
        val there = runCatching { checkNotNull(resolver.openFileDescriptor(entry.uri, "r")).close() }.isSuccess
        require(there) { "Couldn't open $name: it may have been moved or deleted, or its folder is no longer shared with Hven." }
        val type = runCatching { resolver.getType(entry.uri) }.getOrNull() ?: "application/octet-stream"
        return shareFile(context, name, entry.folder, entry.uri, type)
    }

    private fun entry(id: String) =
        requireNotNull(id.toIntOrNull()?.let { found.getOrNull(it - 1) }) { "No file with id $id: search with find_files first." }

    // The start of a found .txt or .md file, at most READ_LIMIT characters.
    fun read(id: String?): ToolResult.Finished {
        val entry = id?.toIntOrNull()?.let { found.getOrNull(it - 1) }
            ?: return ToolResult.Error("No file with id $id: search with find_files first.")
        val name = entry.name.original
        if (name.substringAfterLast('.', "").lowercase() !in TEXT_EXTENSIONS) {
            return ToolResult.Error("$name isn't a text file: only .txt and .md can be read. open_file can show it to the user.")
        }
        val text = try {
            context.contentResolver.openInputStream(entry.uri)?.bufferedReader()?.use { reader ->
                buildString {
                    while (length <= READ_LIMIT) {
                        val c = reader.read()
                        if (c < 0) break
                        append(c.toChar())
                    }
                }
            }
        } catch (e: Exception) {
            null
        } ?: return ToolResult.Error("Couldn't read $name.")
        return ToolResult.Success(when {
            text.isBlank() -> "$name is empty."
            text.length > READ_LIMIT -> text.take(READ_LIMIT) + "\n(first $READ_LIMIT characters; the file goes on)"
            else -> text
        })
    }

    // Ranks the file list, walking the folders first if asked or if there's no list yet.
    private fun search(query: String, walkAgain: Boolean): List<Match<Entry>> {
        val all = walker.submit(Callable { if (walkAgain) walk() else index ?: walk() }).get()
        val start = System.nanoTime()
        return rank(query, all) { it.name }.also {
            Log.i("hven", "find_files: %d files, ranked in %d ms".format(all.size, (System.nanoTime() - start) / 1_000_000))
        }
    }

    // Lists every shared folder into the index. Runs on the walker thread only.
    private fun walk(): List<Entry> {
        val start = System.nanoTime()
        return folders().flatMap(::list).also {
            index = it
            walkedAt = System.currentTimeMillis()
            Log.i("hven", "find_files: walked %d files in %d ms".format(it.size, (System.nanoTime() - start) / 1_000_000))
        }
    }

    // Every file under a shared folder, with its folder path. One query per folder:
    // DocumentsContract returns id, name and type together.
    private fun list(tree: Uri): List<Entry> {
        val files = mutableListOf<Entry>()
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val folders = ArrayDeque(listOf(rootId to "${folderName(tree)}/"))
        while (folders.isNotEmpty()) {
            val (id, path) = folders.removeFirst()
            for (child in children(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id))) {
                if (child.mime == Document.MIME_TYPE_DIR) folders += child.id to "$path${child.name}/"
                else files += Entry(DocumentsContract.buildDocumentUriUsingTree(tree, child.id), FileName(child.name), path)
            }
        }
        return files
    }

    // The children of a folder, as the documents provider lists them.
    private fun children(folder: Uri): List<Child> {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        return context.contentResolver.query(folder, columns, null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(Child(cursor.getString(0), cursor.getString(1) ?: "", cursor.getString(2) ?: ""))
                }
            }
        } ?: emptyList()
    }
}

// A shared folder as the user knows it, e.g. "Documents/Invoices" for the tree "primary:Documents/Invoices".
fun folderName(tree: Uri): String = DocumentsContract.getTreeDocumentId(tree).substringAfter(':')

// A ranked item; close = its name matches the query only with typos.
class Match<T>(val item: T, val close: Boolean)

// A file name, normalized once when the folders are walked, so a search only compares.
class FileName(val original: String) {
    val normal = normalize(original)
    val stem = normalize(original.substringBeforeLast('.'))
    val words = normal.split(" ")
}

// Items whose name matches the query, best first:
// 1. the name without its extension is the query;
// 2. the longest run of query words in the name, as typed;
// 3. the most query words found, as typed or with a typo; then the fewest typos;
// 4. the shorter name, which the match covers more of.
fun <T> rank(query: String, items: List<T>, nameOf: (T) -> FileName): List<Match<T>> {
    class Scored(val item: T, val exact: Boolean, val run: Int, val words: Int, val edits: Int, val length: Int)
    val q = normalize(query)
    val queryWords = q.split(" ").filter { it.isNotEmpty() }
    return items.mapNotNull { item ->
        val fileName = nameOf(item)
        val name = fileName.normal
        val nameWords = fileName.words
        val run = longestRun(queryWords, name, nameWords)
        var words = 0
        var edits = 0
        for (word in queryWords) {
            if (word in nameWords || (word.length >= 3 && word in name)) {
                words++
            } else {
                edits += typo(word, nameWords) ?: continue
                words++
            }
        }
        if (run == 0 && edits == 0) return@mapNotNull null
        Scored(item, q == fileName.stem || q == name, run, words, edits, name.length)
    }.sortedWith(compareBy({ !it.exact }, { -it.run }, { -it.words }, { it.edits }, { it.length }))
        .map { Match(it.item, close = it.run == 0) }
}

// Characters in the longest run of consecutive query words found in the name:
// 13 for "march invoice" in "2026 march invoice final pdf", 7 if only "invoice" is there.
// A run under 3 letters counts only as a whole name word ("cv" in "lucia cv pdf", not "a" in "data").
private fun longestRun(words: List<String>, name: String, nameWords: List<String>): Int {
    var best = 0
    for (i in words.indices) for (j in i until words.size) {
        val phrase = words.subList(i, j + 1).joinToString(" ")
        if (phrase.length > best && phrase in name && (phrase.length >= 3 || phrase in nameWords)) best = phrase.length
    }
    return best
}

// Edits from word to the closest name word, or null if none is close enough: 1 edit for words of
// 3-5 letters, 2 for longer ones. Never for words with digits: 2025 and 2026 are different years.
private fun typo(word: String, nameWords: List<String>): Int? {
    val allowed = when {
        word.length < 3 || word.any { it.isDigit() } -> return null
        word.length <= 5 -> 1
        else -> 2
    }
    return nameWords.filter { abs(it.length - word.length) <= allowed }
        .map { edits(word, it) }
        .filter { it <= allowed }
        .minOrNull()
}

// Damerau-Levenshtein distance: letters added, removed or changed, or two neighbours swapped.
// "invocie" → "invoice" is 1, "invoce" → "invoice" is 1, "tax" → "fax" is 1.
fun edits(a: String, b: String): Int {
    val d = Array(a.length + 1) { i -> IntArray(b.length + 1) { j -> if (i == 0) j else if (j == 0) i else 0 } }
    for (i in 1..a.length) for (j in 1..b.length) {
        val change = if (a[i - 1] == b[j - 1]) 0 else 1
        d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + change)
        if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
            d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
    }
    return d[a.length][b.length]
}

// "Março_Invoice-2026.PDF" → "marco invoice 2026 pdf": lowercase, no accents, - _ . and spaces alike.
fun normalize(text: String): String =
    Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .replace(Regex("[-_.\\s]+"), " ")
        .trim()
