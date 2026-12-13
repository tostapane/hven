// Reads the files packaged with core (the tool catalog and the grammars), the same way on Android and on a laptop.
package io.github.tostapane.hven

// The text of a packaged file, e.g. "tools.json".
fun resource(name: String) =
    checkNotNull(Tool::class.java.getResourceAsStream("/$name")) { "$name isn't packaged." }.bufferedReader().use { it.readText() }
