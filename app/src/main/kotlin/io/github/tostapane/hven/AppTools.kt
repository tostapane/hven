// Hands a request to another app: open an app by name, show a place on the map, search the web.
// This only builds the Intents. Tools.kt launches them, or blocks them in tests.
package io.github.tostapane.hven

import android.content.Context
import android.content.Intent
import android.net.Uri

private const val SEARCH_URL = "https://duckduckgo.com/?q="
private const val MAX_APPS = 5

class App(val name: String, val packageName: String, val activity: String = "")

// The only app with this name, or else the only one with all these whole words ("X" isn't Firefox). Otherwise an
// error with the choices or similar names. The package tells apart apps with the same name, and works as a name.
internal fun chooseApp(query: String, apps: List<App>): App {
    val name = normalize(query)
    require(name.isNotEmpty()) { "Give an app name." }
    val parts = query.split(' ', '(', ')')
    apps.find { it.packageName in parts }?.let { return it }
    val matches = apps.filter { normalize(it.name) == name }
        .ifEmpty { apps.filter { normalize(it.name).split(' ').containsAll(name.split(' ')) } }
    matches.singleOrNull()?.let { return it }
    if (matches.isEmpty()) {
        val similar = rank(query, apps) { FileName(it.name) }.take(MAX_APPS).joinToString { it.item.name }
        throw IllegalArgumentException("No app called '$query'." + if (similar.isEmpty()) "" else " Similar names: $similar.")
    }
    val shown = matches.take(MAX_APPS).joinToString { app ->
        app.name + if (matches.count { it.name == app.name } > 1) " (${app.packageName})" else ""
    }
    val more = if (matches.size > MAX_APPS) " and ${matches.size - MAX_APPS} more" else ""
    throw IllegalArgumentException("Several apps match '$query': $shown$more. Ask the user which one.")
}

class AppTools(private val context: Context) {
    // Tests see these apps instead of the ones the user installed.
    private val testApps = listOf("Calendar", "Camera", "Clock", "Contacts", "Firefox", "Gallery", "Messages", "Organic Maps", "Phone", "Signal")
        .map { App(it, "test." + it.lowercase().replace(" ", "")) }

    // Throws IllegalArgumentException with a message for the model when the request can't be prepared.
    // place: the saved place the destination stands for.
    fun prepare(call: ToolCall, preview: Boolean, place: Memory? = null): PhoneIntent = when (call.name) {
        "open_app" -> {
            val app = chooseApp(call.args.text("name"), if (preview) testApps else installedApps())
            PhoneIntent(launcherIntent().setClassName(app.packageName, app.activity), "Opening ${app.name}.", details = app.name)
        }
        "navigate" -> {
            val destination = place?.value ?: text(call, "destination")
            PhoneIntent(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(destination))),
                "Opening the maps app on '$destination'" + (place?.let { " (${it.key})" } ?: "") + ". The user starts the route there.",
                details = place?.let { "Destination: ${it.value} (${it.key})" })
        }
        else -> {
            val query = text(call, "query")
            PhoneIntent(Intent(Intent.ACTION_VIEW, Uri.parse(SEARCH_URL + Uri.encode(query))),
                "Opening a web search for '$query' in the browser. Hven can't see the results.")
        }
    }

    private fun text(call: ToolCall, key: String) = call.args.text(key).trim().also { require(it.isNotEmpty()) { "Give the $key." } }

    private fun launcherIntent() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    // Every app in the launcher except Hven. The manifest's <queries> makes them visible.
    private fun installedApps(): List<App> {
        val manager = context.packageManager
        return manager.queryIntentActivities(launcherIntent(), 0).map { it.activityInfo }
            .filter { it.packageName != context.packageName }
            .map { App(it.loadLabel(manager).toString(), it.packageName, it.name) }
    }
}
