// The files of the folders the user shared, through Android's folder picker. What to do with them is in core (FileTools.kt).
// The file list is kept in memory: built in the background, walked again when a search finds nothing
// and the list is over a minute old.
package io.github.tostapane.hven

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import java.util.concurrent.Callable
import java.util.concurrent.Executors

private const val WALK_AGAIN_AFTER_MS = 60_000L // a search that finds nothing walks again if the list is older

class PhoneFiles(context: Context) : FileSource {
    private val resolver = context.contentResolver
    private class Child(val id: String, val name: String, val mime: String)

    // Walks the folders, one walk at a time: a search that needs the list waits for a walk in progress.
    private val walker = Executors.newSingleThreadExecutor()
    @Volatile private var index: List<PhoneFile>? = null
    @Volatile private var walkedAt = 0L

    // Walks the shared folders again in the background: at launch and when the folders change.
    fun refresh() = walker.execute { val _ = runCatching { walk() } }

    fun close() = walker.shutdown()

    // The folders shared with Hven. Android keeps the grants across restarts.
    fun folders(): List<Uri> =
        resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }

    fun addFolder(tree: Uri) {
        resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        refresh()
    }

    fun removeFolder(tree: Uri) {
        resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        refresh()
    }

    override fun shared() = folders().isNotEmpty()

    override fun files(): List<PhoneFile> = walker.submit(Callable { index ?: walk() }).get()

    override fun newer(): List<PhoneFile>? =
        if (System.currentTimeMillis() - walkedAt > WALK_AGAIN_AFTER_MS) walker.submit(Callable { walk() }).get() else null

    override fun type(file: PhoneFile): String? = runCatching { resolver.getType(Uri.parse(file.address)) }.getOrNull()

    // Opening it once tells whether it is still there.
    override fun canOpen(file: PhoneFile) =
        runCatching { checkNotNull(resolver.openFileDescriptor(Uri.parse(file.address), "r")).close() }.isSuccess

    override fun read(file: PhoneFile, limit: Int): String? = try {
        resolver.openInputStream(Uri.parse(file.address))?.bufferedReader()?.use { reader ->
            buildString {
                while (length < limit) {
                    val c = reader.read()
                    if (c < 0) break
                    append(c.toChar())
                }
            }
        }
    } catch (e: Exception) {
        null
    }

    // Lists every shared folder into the index. Runs on the walker thread only.
    private fun walk(): List<PhoneFile> {
        val start = System.nanoTime()
        return folders().flatMap(::list).also {
            index = it
            walkedAt = System.currentTimeMillis()
            Log.i("hven", "find_files: walked %d files in %d ms".format(it.size, (System.nanoTime() - start) / 1_000_000))
        }
    }

    // Every file of a shared folder, with its folder path. One query per folder: DocumentsContract returns id, name and
    // type together.
    private fun list(tree: Uri): List<PhoneFile> {
        val files = mutableListOf<PhoneFile>()
        val start = DocumentsContract.getTreeDocumentId(tree)
        val folders = ArrayDeque(listOf(start to "${start.substringAfter(':')}/"))
        while (folders.isNotEmpty()) {
            val (id, path) = folders.removeFirst()
            for (child in children(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id))) {
                if (child.mime == Document.MIME_TYPE_DIR) folders += child.id to "$path${child.name}/"
                else files += PhoneFile(DocumentsContract.buildDocumentUriUsingTree(tree, child.id).toString(), FileName(child.name), path)
            }
        }
        return files
    }

    // The children of a folder, as the documents provider lists them.
    private fun children(folder: Uri): List<Child> {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        return resolver.query(folder, columns, null, null, null)?.use { cursor ->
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
