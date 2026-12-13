// How names are compared: files, contacts, places, lists and cities.
package io.github.tostapane.hven

import java.text.Normalizer

// "Março_Invoice-2026.PDF" → "marco invoice 2026 pdf": lowercase, no accents, - _ . and spaces alike.
fun normalize(text: String): String =
    Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .replace(Regex("[-_.\\s]+"), " ")
        .trim()
