// The file tools: find_files searches the folders the user shared by file name, read_file reads the start of a text file, open_file
// and share_file hand a file to another app. They take a clear name or an #id shown in this chat. Also how names are ranked.
package io.github.tostapane.hven

import kotlin.math.abs

private const val MAX_RESULTS = 5
private const val CLOSE = ", close match"
private val TEXT_EXTENSIONS = setOf("txt", "md")

// One per chat.
class FileTools(private val source: FileSource) {
    // Every file shown in this chat: #N is found[N - 1].
    private val found = mutableListOf<PhoneFile>()

    // The best matches, one per line, e.g. "#3: march-invoice.txt (Documents/Invoices/)".
    fun find(query: String): ToolResult.Finished = try {
        require(query.isNotBlank()) { "No file name to search for." }
        ToolResult.Success(show(search { rank(query, it) { file -> file.name } }).ifEmpty { "No file name matches \"$query\"." })
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message!!)
    }

    // What pick takes from the shared files. If that is nothing, looks at the folders again.
    private fun <T> search(pick: (List<PhoneFile>) -> List<T>): List<T> {
        require(source.shared()) { "No folders are shared with Hven yet: the user can add one with the Folders button." }
        return try {
            pick(source.files()).ifEmpty { source.newer()?.let(pick).orEmpty() }
        } catch (e: Exception) {
            throw IllegalArgumentException("Couldn't list the shared folders.")
        }
    }

    // The first of these files with their ids, which can be used from now on. A name that matches only with typos ends in ", close match".
    private fun show(matches: List<Match<PhoneFile>>): String {
        val lines = matches.take(MAX_RESULTS).map { match ->
            found += match.item
            numbered(found.size, match.item.place) + if (match.close) CLOSE else ""
        }
        val more = matches.size - MAX_RESULTS
        return lines.joinToString("\n") + if (more > 0) "\n$more more not shown." else ""
    }

    // The file shown with this #id. What is written after the id must be its name or path. If only accents or capitals differ, no other
    // file may fit too.
    private fun shown(id: Int, text: String): PhoneFile {
        val file = requireNotNull(found.getOrNull(id - 1)) { "No file with id #$id: use its name, or search with find_files." }
        val written = text.removeSuffix(CLOSE).removePrefix("/")
        fun PhoneFile.texts() = listOf(name.original, place, folder + name.original)
        fun PhoneFile.fits() = texts().any { same(it, written) }
        require(written.isEmpty() || written in file.texts() || file.fits() && (found + search { it }).none { it.address != file.address && it.fits() }) {
            "#$id is ${file.place}, not '$text'. Nothing was done. Use only the #id of the right file, or search with find_files."
        }
        return file
    }

    // The file a call is about: an #id shown in this chat, or the only file with all these words in its name, as typed. A similar
    // name is only a suggestion.
    private fun file(reference: String, trace: Trace): PhoneFile {
        val file = shownId(reference)?.let { (id, text) -> shown(id, text) } ?: run {
            // With its folder, as a path or as we show it: exactly that file. If no shared folder is the one before the slash, the slash
            // is part of the name: "invoice 5/6".
            val place = places(reference.trim()).firstOrNull { (_, folder) -> search { files -> files.filter { same(it.folder.trim('/'), folder) } }.isNotEmpty() }
            val placed = place != null
            val shown = place?.first ?: reference
            val name = normalize(shown)
            require(name.isNotEmpty()) { "Say which file." }
            val matches = search { files ->
                if (place != null) {
                    val there = files.filter { same(it.folder.trim('/'), place.second) && same(it.name.original, shown) }
                    there.filter { it.folder.trim('/') == place.second && it.name.original == shown }.ifEmpty { there } // Résumé.txt next to Resume.txt
                } else files.filter { file -> name.split(' ').all(file.name::has) }
            }
            trace.lookup = Lookup("find_files", matches.joinToString("\n") { it.place }.ifEmpty { "No file name matches \"$reference\"." })
            require(matches.isNotEmpty()) {
                val similar = show(search { rank(shown, it) { file -> file.name } })
                (if (placed) "There is no file '$reference'." else "No file name has all the words '$reference'.") + if (similar.isEmpty()) "" else " Similar names:\n$similar\nAsk the user if it isn't clear which one."
            }
            requireNotNull(matches.singleOrNull() ?: matches.singleOrNull { name == it.name.stem || name == it.name.normal }) {
                "Several files match '$reference':\n${show(matches.map { Match(it, close = false) })}\nAsk the user which one, then use its #id."
            }
        }
        trace.target = file.address
        trace.resolved = file.place
        return file
    }

    fun open(reference: String, trace: Trace): AppAction {
        val file = file(reference, trace)
        val name = file.name.original
        val type = requireNotNull(source.type(file)) { "Couldn't find $name: it may have been moved or deleted." }
        return AppAction(AppRequest.OpenFile(file, type), "Opening $name.", details = file.place)
    }

    // Any file can be shared, whatever its type. The user sees which one first, unless the chat already showed it.
    fun share(reference: String, trace: Trace): AppAction {
        val file = file(reference, trace)
        val name = file.name.original
        require(source.canOpen(file)) { "Couldn't open $name: it may have been moved or deleted, or its folder is no longer shared with Hven." }
        return AppAction(AppRequest.ShareFile(file), "Opened the share menu for $name. $SHARED",
            confirmation = if (shownId(reference) == null) "Share:\n${file.place}" else null, details = file.place)
    }

    // The start of a .txt or .md file, at most READ_LIMIT characters.
    fun read(reference: String, trace: Trace): ToolResult.Finished {
        val file = try {
            file(reference, trace)
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message!!)
        }
        val name = file.name.original
        if (name.substringAfterLast('.', "").lowercase() !in TEXT_EXTENSIONS) {
            return ToolResult.Error("$name isn't a text file: only .txt and .md can be read. open_file can show it to the user.")
        }
        val text = source.read(file, READ_LIMIT + 1) ?: return ToolResult.Error("Couldn't read $name.")
        return ToolResult.Success(when {
            text.isBlank() -> "$name is empty."
            text.length > READ_LIMIT -> text.take(READ_LIMIT) + "\n(first $READ_LIMIT characters; the file goes on)"
            else -> text
        })
    }
}

// "march-invoice.txt (Documents/Invoices/)", as we show it.
private val PhoneFile.place get() = "${name.original} ($folder)"

// The names and folders that a text can mean: "a.txt (B (1)/)", split at each bracket because both can have some, or the path "B (1)/a.txt".
private fun places(text: String): List<Pair<String, String>> {
    val shown = text.removeSuffix(CLOSE)
    val brackets = if (shown.endsWith("/)")) shown.indices.filter { shown[it] == '(' } else emptyList()
    return brackets.map { shown.take(it).trim() to shown.substring(it + 1, shown.length - 2).trim('/') } +
        if ('/' in text) listOf(text.substringAfterLast('/') to text.substringBeforeLast('/').trim('/')) else emptyList()
}

// The same name or path, but for capitals and Latin accents.
private fun same(a: String, b: String) = unaccented(a) == unaccented(b)

// A ranked item; close = its name matches the query only with typos.
class Match<T>(val item: T, val close: Boolean)

// A file name, normalized once when the folders are walked, so a search only compares.
class FileName(val original: String) {
    val normal = normalize(original)
    val stem = normalize(original.substringBeforeLast('.'))
    val words = normal.split(" ")

    // Whether the name has this word, or part of a word if it has at least 3 letters.
    fun has(word: String) = word in words || word.length >= 3 && word in normal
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
            if (fileName.has(word)) {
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
