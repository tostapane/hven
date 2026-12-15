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

// "#12" → 12. Null for anything else: those are words to look for.
fun shownId(reference: String): Int? = Regex("#(\\d{1,9})").matchEntire(reference.trim())?.groupValues?.get(1)?.toInt()
