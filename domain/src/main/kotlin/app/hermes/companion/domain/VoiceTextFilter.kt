package app.hermes.companion.domain

/**
 * Text processing utilities for real-time speech synthesis and conversational voice streaming.
 */
object VoiceTextFilter {
    private val codeFence = Regex("```[\\s\\S]*?```")
    private val inlineCode = Regex("`[^`]*`")
    private val markdownLink = Regex("\\[([^\\]]+)\\]\\([^)]+\\)")
    /** Ends on a character that can belong to a URL, so the sentence punctuation after it is left alone. */
    private val bareUrl = Regex("https?://\\S*[^\\s.,;:!?)\\]'\"]")
    private val citation = Regex("\\s*\\[\\d+(?:\\s*[,\\u2013-]\\s*\\d+)*]")
    private val listMarker = Regex("(?m)^[ \\t]*(?:[-*\\u2022]|\\d{1,3}[.)])[ \\t]+")
    private val emphasis = Regex("[*#~]+")
    // Letters, combining marks and digits of any script count as part of a word, so an underscore inside Indic or other text is left alone.
    private val wordEdgeUnderscore = Regex("(?<![\\p{L}\\p{M}\\p{N}])_+|_+(?![\\p{L}\\p{M}\\p{N}])")
    private val innerUnderscore = Regex("(?<=[A-Za-z0-9])_+(?=[A-Za-z0-9])")
    /** A dash used as punctuation; a spaced hyphen between two numbers is arithmetic and stays. */
    private val spacedDash = Regex("\\s*(?:\\u2014|\\u2013|(?<!\\d)\\s-\\s|\\s-\\s(?!\\d)|--)\\s*")
    private val numberRange = Regex("(?<=\\d)\\s*\\u2013\\s*(?=\\d)")
    private val parenthetical = Regex("\\s*\\(([^()]*)\\)")
    private val strayBrackets = Regex("[\\[\\]{}]")
    private val strayParentheses = Regex("[()]")
    private val pictograph = "[\\u2300-\\u23FF\\u2600-\\u27BF\\u2B00-\\u2BFF\\x{1F000}-\\x{1FAFF}]"
    // A joiner is removed only as part of an emoji sequence; in Indic and other scripts it is part of the text.
    private val emoji = Regex("$pictograph\\uFE0F?(?:\\u200D$pictograph\\uFE0F?)*|\\uFE0F")
    private val doubledPunctuation = Regex("\\s*,(?:\\s*,)+")
    private val commaBeforeStop = Regex("\\s*,\\s*(?=[.!?:;])")
    private val commaAtLineStart = Regex("(?m)^\\s*,\\s*")
    private val spacesBeforePunctuation = Regex("[ \\t]+(?=[,.!?:;])")
    private val blankRuns = Regex("[ \\t]*\\n[ \\t\\n]*")

    /**
     * Turn model text into something a speaker would say: no markdown, code, links or symbols read out, and the
     * dashes and brackets that text engines pause on inconsistently become plain commas. Idempotent, so it is safe
     * to run again on each clause. Underscores inside identifiers become spaces rather than being deleted.
     */
    fun cleanForSpeech(raw: String): String {
        var text = raw
            .replace(codeFence, " code snippet. ")
            .replace(inlineCode, " ")
            .replace(markdownLink, "$1")
            .replace(bareUrl, "link")
            .replace(citation, "")
            .replace(listMarker, "")
            .replace(emoji, "")
            .replace(emphasis, "")
            .replace(wordEdgeUnderscore, "")
            .replace(innerUnderscore, " ")
            .replace(numberRange, " to ")
            .replace(spacedDash, ", ")
            .replace("->", " to ")
            .replace("\u2192", " to ")
            .replace(strayBrackets, "")
            .replace("&", " and ")
            .replace(Regex("(?<=\\d)%"), " percent")
        // Innermost first, so nested parentheses are all gone after one call and a second call changes nothing.
        var guard = 0
        while (guard++ < 20 && parenthetical.containsMatchIn(text)) text = text.replace(parenthetical) { ", ${it.groupValues[1].trim()}," }
        text = text
            .replace(strayParentheses, "")
            .replace(doubledPunctuation, ",")
            .replace(commaBeforeStop, "")
            .replace(commaAtLineStart, "")
            .replace(spacesBeforePunctuation, "")
            .replace(blankRuns, "\n")
            .replace(Regex("[ \\t]{2,}"), " ")
        return text.trim().trimEnd(',').trim()
    }

    /**
     * Splits streaming text into completed clauses and remaining pending buffer.
     * Cuts on natural boundaries: '?', '!', '\n', ':', and '.' followed by whitespace.
     */
    fun extractNextClause(buffer: String): Pair<String, String>? {
        if (buffer.isBlank()) return null

        var cutIdx = -1
        for (i in buffer.indices) {
            val ch = buffer[i]
            if (ch == '?' || ch == '!' || ch == '\n' || ch == ':') {
                cutIdx = i + 1
                break
            } else if (ch == '.' && (i + 1 < buffer.length && buffer[i + 1].isWhitespace())) {
                cutIdx = i + 1
                break
            }
        }

        if (cutIdx > 0) {
            val clause = buffer.substring(0, cutIdx).trim()
            val remaining = buffer.substring(cutIdx)
            return Pair(clause, remaining)
        }

        return null
    }
}
