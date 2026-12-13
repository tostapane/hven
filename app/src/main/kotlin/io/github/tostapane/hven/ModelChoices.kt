// The model files on this phone and what the user chose last. Every file appears once: whether its model reasons first is
// part of how we validated it (ModelConfig.MODELS), not something this screen changes.
package io.github.tostapane.hven

import android.content.Context
import java.io.File

class InstalledModel(val config: ModelConfig, val bytes: Long)

class ModelChoices(context: Context) {
    companion object {
        var testStart = false // started by a script from adb: its model, or the default one, whatever the user chose
    }

    private val folder = context.getExternalFilesDir(null)
    private val saved = context.getSharedPreferences("choices", Context.MODE_PRIVATE)

    // The file name of the last model that started.
    var last: String?
        get() = saved.getString("model", null)
        set(name) = saved.edit().putString("model", name).apply()

    var showReasoning: Boolean
        get() = saved.getBoolean("show_reasoning", false)
        set(show) = saved.edit().putBoolean("show_reasoning", show).apply()

    // The default settings win when a file has several.
    fun installed(): List<InstalledModel> = ModelConfig.MODELS.values.groupBy { it.fileName }.mapNotNull { (name, configs) ->
        val file = File(folder, name)
        if (file.isFile) InstalledModel(configs.find { it === ModelConfig.standard } ?: configs.first(), file.length()) else null
    }

    // What to load when Hven opens: the last one, or the only one. Null: the user has to choose.
    fun first(installed: List<InstalledModel>) = (installed.find { it.config.fileName == last } ?: installed.singleOrNull())?.config
}
