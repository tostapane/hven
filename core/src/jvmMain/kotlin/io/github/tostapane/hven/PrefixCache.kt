// The model's memory right after the system prompt, kept in a file so the app doesn't read the prompt at every start.
// Nothing here knows Android or llama.cpp: it stores bytes, and gives them back only if they are intact and still fit.
package io.github.tostapane.hven

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest

private const val FORMAT = "1" // of the file, below
private const val CHECKSUM = 32 // bytes of a SHA-256

internal fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

// The file: SHA-256 of all that follows, length of the key, the key ("name=value" lines), the model's memory.
// key: everything that makes a saved copy wrong when it changes. One file per name, so a new copy replaces the old one.
class PrefixCache(folder: File, name: String, key: Map<String, String>) {
    private val file = File(folder, "$name.prefix")
    private val key = mapOf("format" to FORMAT) + key

    // Why the last load() found nothing: "none saved", "damaged" or "... changed".
    var miss: String? = null
        private set

    // The saved copy, mapped: Android can drop it from memory and read it again. Null, and the file is gone, if it can't be used.
    fun load(): ByteBuffer? {
        miss = null
        if (!file.exists()) return refuse("none saved")
        return try {
            val all = FileChannel.open(file.toPath(), READ).use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
            val checksum = ByteArray(CHECKSUM).also(all::get)
            if (!checksum.contentEquals(checksum(all.duplicate()))) return refuse("damaged")
            val saved = ByteArray(all.getInt()).also(all::get).decodeToString().lines().associate { it.substringBefore('=') to it.substringAfter('=') }
            val changed = key.keys.firstOrNull { saved[it] != key[it] }
            if (changed != null) refuse("$changed changed") else all.slice()
        } catch (e: IOException) {
            refuse("damaged")
        } catch (e: RuntimeException) { // shorter than its own lengths say
            refuse("damaged")
        }
    }

    // Saves a copy and returns it as load() does. Null if it can't be written, e.g. with the storage full.
    // The new file appears complete or not at all, even if the app dies here.
    fun save(state: ByteBuffer): ByteBuffer? {
        val staging = File(file.path + ".tmp")
        try {
            val lines = key.entries.joinToString("\n") { "${it.key}=${it.value}" }.toByteArray()
            val header = ByteBuffer.allocate(4 + lines.size).putInt(lines.size).put(lines).flip() as ByteBuffer
            FileChannel.open(staging.toPath(), CREATE, WRITE, TRUNCATE_EXISTING).use { out ->
                for (part in listOf(ByteBuffer.wrap(checksum(header.duplicate(), state.duplicate())), header, state.duplicate())) {
                    while (part.hasRemaining()) out.write(part)
                }
                out.force(true)
            }
            Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE)
        } catch (e: IOException) {
            staging.delete()
            return null
        }
        return load()
    }

    fun delete() { file.delete() }

    private fun refuse(reason: String): ByteBuffer? {
        miss = reason
        delete()
        return null
    }

    private fun checksum(vararg parts: ByteBuffer): ByteArray =
        MessageDigest.getInstance("SHA-256").also { digest -> parts.forEach(digest::update) }.digest()
}
