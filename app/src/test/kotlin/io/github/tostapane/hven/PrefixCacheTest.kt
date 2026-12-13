// The saved system prompt: it comes back exactly as saved, or not at all.
package io.github.tostapane.hven

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

class PrefixCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = mapOf("model" to "100 bytes, 5", "prompt" to sha256("You are Hven."), "engine" to "620d222 f16")
    private val state = ByteArray(10_000) { (it * 7).toByte() }
    private val file get() = File(folder.root, "model.prefix")

    private fun cache(key: Map<String, String> = this.key, root: File = folder.root) = PrefixCache(root, "model", key)
    private fun save() = cache().save(ByteBuffer.wrap(state))
    private fun ByteBuffer.bytes() = ByteArray(remaining()).also { duplicate().get(it) }

    @Test
    fun givesBackWhatWasSaved() {
        val cache = cache()
        assertNull(cache.load())
        assertEquals("none saved", cache.miss)
        assertEquals(state.toList(), save()!!.bytes().toList())
        assertEquals(state.toList(), cache.load()!!.bytes().toList())
        assertNull(cache.miss)
        assertEquals(listOf("model.prefix"), folder.root.list()!!.toList())
    }

    @Test
    fun refusesACopyMadeFromSomethingElse() {
        for (part in key.keys) {
            save()
            val cache = cache(key + (part to "other"))
            assertNull(cache.load())
            assertEquals("$part changed", cache.miss)
            assertFalse(file.exists())
        }
    }

    // One bit anywhere: in the checksum, the key's length, the key and the model's memory.
    @Test
    fun refusesADamagedFile() {
        for (at in listOf(0L, 32L, 35L, 40L, 5_000L, -1L)) {
            save()
            RandomAccessFile(file, "rw").use {
                val place = if (at < 0) it.length() - 1 else at
                it.seek(place)
                val byte = it.read()
                it.seek(place)
                it.write(byte xor 4)
            }
            val cache = cache()
            assertNull(cache.load())
            assertEquals("damaged", cache.miss)
            assertFalse(file.exists())
        }
        for (length in listOf(0L, 20L, 34L, 100L, 9_000L)) {
            save()
            RandomAccessFile(file, "rw").use { it.setLength(length) }
            assertNull(cache().load())
        }
    }

    @Test
    fun anInterruptedOrFailedSaveLeavesNothingWrong() {
        File(folder.root, "model.prefix.tmp").writeText("half a file")
        assertNull(cache().load())
        assertEquals(state.toList(), save()!!.bytes().toList())
        assertNull(cache(root = File(folder.root, "missing")).save(ByteBuffer.wrap(state)))
    }
}
