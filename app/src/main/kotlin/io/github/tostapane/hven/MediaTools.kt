// Media keys for the current player, the media volume and music searches. No permission needed.
// Android doesn't say whether a player reacted to a key, so the replies only say it was sent.
package io.github.tostapane.hven

import android.app.SearchManager
import android.content.Intent
import android.media.AudioManager
import android.media.AudioManager.STREAM_MUSIC
import android.provider.MediaStore
import android.view.KeyEvent
import kotlin.math.roundToInt

private const val TEST_VOLUME = 50
private const val TEST_STEP = 10

class MediaTools(private val audio: () -> AudioManager) {
    // Tests change this percentage instead of the phone's volume. phone_status reads it too.
    private var testVolume = TEST_VOLUME

    fun forget() {
        testVolume = TEST_VOLUME
    }

    // The media volume in percent, as phone_status shows it.
    fun percent(preview: Boolean) = percent(level(preview), max(preview))

    // One step up or down, or a percentage. The ringer stays as it is. Android can refuse a change or allow only
    // part of it (hearing protection, fixed volume), so the reply has the volume read back afterwards.
    fun volume(direction: String?, percent: Int?, preview: Boolean): ToolResult.Finished {
        if ((direction == null) == (percent == null)) return ToolResult.Error("Give either a direction or a percent.")
        if (percent != null && percent !in 0..100) return ToolResult.Error("The percent must be from 0 to 100.")
        val max = max(preview)
        val min = if (preview) 0 else audio().getStreamMinVolume(STREAM_MUSIC)
        val before = level(preview)
        val target = percent?.let { volumeLevel(it, min, max) }
        val up = direction == "up"
        try {
            when {
                preview -> testVolume = target ?: (before + if (up) TEST_STEP else -TEST_STEP).coerceIn(min, max)
                target != null -> audio().setStreamVolume(STREAM_MUSIC, target, 0)
                else -> audio().adjustStreamVolume(STREAM_MUSIC, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0)
            }
        } catch (e: SecurityException) {
            return ToolResult.Error("Android denied the volume change. Media volume is ${percent(preview)}%.")
        }
        val after = level(preview)
        val now = percent(after, max)
        return when {
            target != null && after != target -> ToolResult.Error("Android didn't allow that level. Media volume is $now%.")
            target == null && after == before && before == (if (up) max else min) ->
                ToolResult.Success("Media volume is already at its ${if (up) "highest" else "lowest"}, $now%.")
            target == null && after == before -> ToolResult.Error("Android didn't change the media volume. It is $now%.")
            else -> ToolResult.Success("Media volume $now%.")
        }
    }

    private fun level(preview: Boolean) = if (preview) testVolume else audio().getStreamVolume(STREAM_MUSIC)

    private fun max(preview: Boolean) = if (preview) 100 else audio().getStreamMaxVolume(STREAM_MUSIC)

    private fun percent(level: Int, max: Int) = (level * 100f / max).roundToInt()

    // Presses a media button. Android passes it to the current or most recent player.
    fun control(action: String, preview: Boolean): ToolResult.Finished {
        val key = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            else -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        if (!preview) for (press in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) audio().dispatchMediaKeyEvent(KeyEvent(press, key))
        return ToolResult.Success("Sent '$action' to the media player. Hven can't see whether it reacted.")
    }

    // Any kind of music: the player decides whether the words are an artist, a song, an album or a genre.
    fun play(search: String): PhoneIntent {
        val query = search.trim()
        require(query.isNotEmpty()) { "Give the query." }
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            .putExtra(SearchManager.QUERY, query)
        return PhoneIntent(intent, "Asked the music app to play '$query'. Hven can't see whether it started.")
    }
}

// The phone's volume level closest to a percentage. Only 0% is silent.
internal fun volumeLevel(percent: Int, min: Int, max: Int) =
    if (percent == 0) min else (percent * max / 100f).roundToInt().coerceIn(maxOf(min, 1), max)
