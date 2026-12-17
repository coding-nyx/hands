package app.hermes.companion.design

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SymbolPathsTest {
    @Test fun everySymbolHasParseablePathData() {
        assertEquals(67, symbolNames.size)
        symbolNames.forEach { name ->
            val vector = symbolVector(name)
            assertEquals(name, 960f, vector.viewportWidth)
            assertTrue(name, SymbolPaths.getValue(name).first() in "Mm")
        }
    }

    @Test fun directionalSymbolsMirrorInRtl() {
        assertEquals(setOf("arrow_back", "chevron_right", "send", "reply", "turn_right"), symbolNames.filter { symbolVector(it).autoMirror }.toSet())
    }

    @Test fun onlyTheThreeDeliberateFilledVariantsExist() {
        assertEquals(listOf("mic_filled", "error_filled", "check_circle_filled"), symbolNames.filter { it.endsWith("_filled") })
    }

    @Test fun noSymbolFontResourceRemains() {
        assertFalse(File("src/main/res/font/material_symbols_outlined.ttf").exists())
        assertTrue(File("src/main/res/font").listFiles().orEmpty().none { "symbol" in it.name })
    }

    /**
     * A name missing from [SymbolPaths] silently renders as "help", so every literal that can flow into a
     * symbol must be bundled. In each main-source file that draws symbols, candidates are: literals in the
     * first argument of a symbol call or symbol-taking helper (including inline `when`/`if`), named
     * `symbol =` / `icon =` style arguments, and `when` right-hand sides (helpers like `permissionSymbol`).
     * Only candidates that are real Material Symbol names (tools/material-symbols-names.txt) are checked,
     * so ordinary keys and copy never trip it.
     */
    @Test fun everySymbolNamedInSourceIsBundled() {
        val catalog = File("tools/material-symbols-names.txt").readLines().filter { it.isNotBlank() && !it.startsWith("#") }.toSet()
        assertTrue(catalog.size > 3000)
        val literal = Regex(""""([a-z][a-z0-9_]*)"""")
        val call = Regex("""\b(?:StudioSymbol|MaterialSymbol|EmptyState|SymbolButton|CallControl|PermissionRow|SampleDeviceButton|HeaderChip|ControlIcon)\(""")
        val named = Regex("""\b(?:symbol|trailingSymbol|leadingSymbol|icon|glyph)\s*=\s*"([a-z][a-z0-9_]*)"""")
        val arrow = Regex("""->\s*"([a-z][a-z0-9_]*)"""")
        val used = File("..").canonicalFile.walkTopDown()
            .onEnter { it.name != "build" && !it.name.startsWith(".") && it.name != "third_party" }
            .filter { it.isFile && it.extension == "kt" && "/src/main/" in it.path }
            .flatMap { f ->
                val text = f.readText()
                if (!text.contains("Symbol(")) return@flatMap emptySequence()
                (call.findAll(text).flatMap { m -> literal.findAll(firstArgument(text, m.range.last + 1)).map { it.groupValues[1] } } +
                    named.findAll(text).map { it.groupValues[1] } + arrow.findAll(text).map { it.groupValues[1] })
                    .filter { it in catalog }.map { it to f.name }
            }.toSet()
        assertTrue("expected to find symbol call sites", used.any { it.first == "smart_toy" })
        val missing = used.filter { (name, _) -> name !in SymbolPaths }.sortedBy { it.first }
        assertTrue("Symbols used but not bundled (add them to tools/material-symbols-source.json): $missing", missing.isEmpty())
    }

    @Test fun guardCatchesWhenBranchesAndHelperArguments() {
        val text = """val icon = when (tag) { "nav.connections" -> "link" }; StudioSymbol(if (on) "wifi" else "mic", color)"""
        assertEquals(listOf("wifi", "mic"), Regex(""""([a-z][a-z0-9_]*)"""").findAll(firstArgument(text, text.indexOf("StudioSymbol(") + 13)).map { it.groupValues[1] }.toList())
        assertTrue(Regex("""->\s*"([a-z][a-z0-9_]*)"""").findAll(text).any { it.groupValues[1] == "link" })
    }

    /** The source text of the argument starting at [start], up to its top-level comma or closing paren. */
    private fun firstArgument(text: String, start: Int): String {
        var depth = 0
        var i = start
        while (i < text.length) {
            when (text[i]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> if (depth == 0) return text.substring(start, i) else depth--
                ',' -> if (depth == 0) return text.substring(start, i)
                '"' -> i = text.indexOf('"', i + 1).let { if (it < 0) text.length else it }
            }
            i++
        }
        return text.substring(start)
    }
}
