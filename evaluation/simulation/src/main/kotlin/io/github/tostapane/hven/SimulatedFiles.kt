// The made-up files that tests search and read, in the order the phone's JSON lists them.
package io.github.tostapane.hven

import kotlinx.serialization.json.JsonObject

private val types = mapOf("txt" to "text/plain", "md" to "text/markdown", "jpg" to "image/jpeg", "pdf" to "application/pdf")

internal class SimulatedFiles(files: List<JsonObject>, private val allowed: () -> Boolean) : FileSource {
    private val texts = files.associate { it.text("path") to it.text("content") }
    private val files = texts.keys.map { path ->
        PhoneFile(path, FileName(path.substringAfterLast('/')), path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" })
    }

    override fun shared() = allowed()

    override fun files() = if (allowed()) files else emptyList()

    override fun newer() = null

    override fun type(file: PhoneFile) = types[file.address.substringAfterLast('.')]

    override fun canOpen(file: PhoneFile) = file.address in texts

    override fun read(file: PhoneFile, limit: Int) = texts[file.address]?.take(limit)
}
