package app.hermes.companion.domain

/** One-line plain text for conversation rows: markdown markers and code fences never show as symbols. */
object MessagePreview {
    private val fence = Regex("```[^\\n]*\\n?")
    private val image = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val link = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    /** Line-start headings, and ones a server already flattened into a single line. */
    private val heading = Regex("(?m)(^|\\s)#{1,6}\\s+")
    private val quote = Regex("(?m)^\\s{0,3}>\\s?")
    private val bullet = Regex("(?m)^\\s*(?:[-*+]|\\d+[.)])\\s+")
    private val emphasis = Regex("(\\*\\*|__|~~|\\*|_)(?=\\S)(.+?)(?<=\\S)\\1")
    private val think = Regex("<think>[\\s\\S]*?(?:</think>|$)")
    private val separator = Regex("\\s·\\s")
    private val whitespace = Regex("\\s+")
    private val email = Regex("[\\w.+-]+@[\\w-]+\\.[\\w.-]+")

    fun plain(raw: String, limit: Int = 160): String {
        var text = think.replace(raw, " ")
        text = fence.replace(text, " ")
        text = image.replace(text) { it.groupValues[1] }
        text = link.replace(text) { it.groupValues[1] }
        text = heading.replace(text) { it.groupValues[1] }
        text = quote.replace(text, "")
        text = bullet.replace(text, "")
        text = emphasis.replace(text) { it.groupValues[2] }
        text = text.replace("`", "").replace(whitespace, " ").trim()
        return clip(text, limit)
    }

    /**
     * The single roster line under a bot or chat title: the first non-blank line, plain text.
     * Status dumps ("Personal · me@x.com · 0 unread …") collapse to their first segment, so a
     * tool's structured output never reads as a message. Blank means "no messages yet".
     */
    fun rosterLine(raw: String, fromUser: Boolean = false, limit: Int = 120): String {
        val line = think.replace(raw, " ").lineSequence().map { plain(it, Int.MAX_VALUE) }.firstOrNull { it.isNotBlank() } ?: return ""
        val separators = separator.findAll(line).count()
        // An address alone is ordinary prose ("Mail priya@x.com"); with a separator it is a status dump.
        val structured = separators >= 3 || (separators >= 1 && email.containsMatchIn(line))
        val text = if (structured) separator.split(line).first().trim().trimEnd('.', ',', ':') + "…" else line
        val clipped = clip(text, limit)
        return if (fromUser) "You: $clipped" else clipped
    }

    /** Ellipsis at [limit] chars without splitting a surrogate pair (emoji stay whole). */
    private fun clip(text: String, limit: Int): String {
        if (text.length <= limit) return text
        var end = limit - 1
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd() + "…"
    }
}
