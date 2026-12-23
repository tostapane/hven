// How names are compared: files, contacts, places, lists and cities. Also how the model points to something it was shown.
package io.github.tostapane.hven

import java.text.Normalizer

// "Março_Invoice-2026.PDF" → "marco invoice 2026 pdf": lowercase, no accents, - _ . and spaces alike.
fun normalize(text: String): String =
    Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .replace(Regex("[-_.\\s]+"), " ")
        .trim()

// "#3: Paint\n  Second coat": an item the model can point to. Its own lines are indented, so a line that starts like this is
// always Hven's id, never the user's text.
fun numbered(id: Any, text: String) = "#$id: " + text.replace("\n", "\n  ")

// The text without capitals and without the accents on these letters. The marks of other scripts stay: there they change the word.
fun unaccented(text: String, letters: String = "\\p{IsLatin}"): String =
    Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("(?<=[$letters])\\p{Mn}+"), "")

// "#12: Paint", as an item was shown → 12 and "Paint". "#12" → 12 and "". Null for anything else: those are words to look for.
fun shownId(reference: String): Pair<Int, String>? =
    Regex("#(\\d{1,9})(?::\\s*(.*))?", RegexOption.DOT_MATCHES_ALL).matchEntire(reference.trim())?.destructured?.let { (id, text) -> id.toInt() to text }
