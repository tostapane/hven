// Checks find_files' ranking on a made-up folder: exact names, fragments, typos, accents, no match.
// Runs on the laptop: ./gradlew test
package io.github.tostapane.hven

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RankTest {
    private val names = listOf(
        "march-invoice.pdf",
        "2026-march-invoice-final.pdf",
        "invoice.pdf",
        "2026-march-invoce.pdf",
        "February_Invoice.txt",
        "Tax return 2025.pdf",
        "tax-receipts.md",
        "fax-cover.docx",
        "notes.md",
        "Meeting notes 2026-03-12.txt",
        "Lucía CV.pdf",
        "lucia-cover-letter.md",
        "IMG_20260312_101500.jpg",
        "passport-scan.pdf",
        "Passport renewal checklist.txt",
        "recipe-lasagna.md",
        "todo.md",
        "budget_2026.xlsx",
        "Budget 2025 FINAL v2.xlsx",
        "contract_apartment_signed.pdf",
        "README.md",
    ).map(::FileName)

    private fun ranked(query: String) = rank(query, names) { it }.map { Match(it.item.original, it.close) }
    private fun top(query: String) = ranked(query).map { it.item }

    @Test
    fun exactNameFirst() {
        assertEquals("march-invoice.pdf", top("march invoice")[0])
        assertEquals("march-invoice.pdf", top("march-invoice.pdf")[0])
        assertEquals("invoice.pdf", top("invoice")[0])
        assertEquals("notes.md", top("notes")[0])
        assertEquals("README.md", top("readme")[0])
        assertEquals("todo.md", top("TODO")[0])
        assertEquals("Lucía CV.pdf", top("cv")[0])
    }

    @Test
    fun longerExactRunBeforeShorter() {
        assertEquals(listOf("march-invoice.pdf", "2026-march-invoice-final.pdf"), top("march invoice").take(2))
        assertEquals("Meeting notes 2026-03-12.txt", top("meeting notes")[0])
        assertEquals("Tax return 2025.pdf", top("tax return")[0])
        assertEquals("recipe-lasagna.md", top("lasagna recipe")[0])
        assertEquals("contract_apartment_signed.pdf", top("apartment contract")[0])
    }

    @Test
    fun shorterNameWinsATie() {
        assertEquals("passport-scan.pdf", top("passport")[0])
        assertEquals("Lucía CV.pdf", top("lucia")[0])
    }

    @Test
    fun separatorsCaseAndAccentsDontMatter() {
        assertEquals("Lucía CV.pdf", top("LUCIA cv")[0])
        assertEquals("Lucía CV.pdf", top("lucía")[0])
        assertEquals("IMG_20260312_101500.jpg", top("img 20260312")[0])
        assertEquals("budget_2026.xlsx", top("budget 2026")[0])
    }

    @Test
    fun allWordsAsTypedBeatATypo() {
        assertEquals("Budget 2025 FINAL v2.xlsx", top("2025 budget")[0])
        assertEquals("march-invoice.pdf", top("marhc invoice")[0])
    }

    @Test
    fun typosFoundButMarkedClose() {
        for (query in listOf("invocie", "pasport", "contrct", "recipt")) {
            val matches = ranked(query)
            assertTrue("$query found nothing", matches.isNotEmpty())
            assertTrue("$query: every match should be close", matches.all { it.close })
        }
        assertEquals("invoice.pdf", top("invocie")[0])
        assertEquals("contract_apartment_signed.pdf", top("contrct")[0])
    }

    @Test
    fun exactMatchesComeBeforeCloseOnes() {
        val tax = ranked("tax")
        assertEquals(listOf("tax-receipts.md", "Tax return 2025.pdf"), tax.take(2).map { it.item })
        assertTrue(tax.take(2).none { it.close })
        assertEquals("fax-cover.docx", tax.last().item)
        assertTrue(tax.last().close)
    }

    @Test
    fun noMatch() {
        for (query in listOf("dentist", "xyz", "a", "", "   ", "2027")) {
            assertEquals("query \"$query\"", emptyList<String>(), top(query))
        }
    }

    @Test
    fun editDistance() {
        assertEquals(0, edits("invoice", "invoice"))
        assertEquals(1, edits("invocie", "invoice"))
        assertEquals(1, edits("invoce", "invoice"))
        assertEquals(1, edits("tax", "fax"))
        assertEquals(2, edits("invoice", "invoiec2"))
        assertEquals(3, edits("", "abc"))
    }
}
