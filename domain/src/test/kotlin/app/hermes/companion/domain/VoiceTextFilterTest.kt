package app.hermes.companion.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceTextFilterTest {

    @Test
    fun cleanForSpeechStripsMarkdownElements() {
        val input = "Hello **world**, check this `git status` and [click here](https://hermes.ai) for details."
        val cleaned = VoiceTextFilter.cleanForSpeech(input)
        assertEquals("Hello world, check this and click here for details.", cleaned)
    }

    @Test
    fun cleanForSpeechReplacesCodeBlocks() {
        val input = "Here is the plan:\n```kotlin\nval x = 1\n```\nAll done."
        val cleaned = VoiceTextFilter.cleanForSpeech(input)
        assertEquals("Here is the plan:\ncode snippet.\nAll done.", cleaned)
    }

    @Test
    fun extractNextClauseSplitsOnQuestionMark() {
        val text = "Are you ready? Let's proceed."
        val result = VoiceTextFilter.extractNextClause(text)
        assertEquals("Are you ready?", result?.first)
        assertEquals(" Let's proceed.", result?.second)
    }

    @Test
    fun extractNextClauseSplitsOnPeriodFollowedByWhitespace() {
        val text = "Task completed. Starting next job."
        val result = VoiceTextFilter.extractNextClause(text)
        assertEquals("Task completed.", result?.first)
        assertEquals(" Starting next job.", result?.second)
    }

    @Test
    fun extractNextClauseDoesNotSplitOnDecimalNumbers() {
        val text = "The version is 3.14159 and growing"
        val result = VoiceTextFilter.extractNextClause(text)
        assertNull(result)
    }

    @Test
    fun extractNextClauseSplitsOnExclamation() {
        val text = "Alert triggered! Please check console."
        val result = VoiceTextFilter.extractNextClause(text)
        assertEquals("Alert triggered!", result?.first)
        assertEquals(" Please check console.", result?.second)
    }

    @Test
    fun extractNextClauseSplitsOnNewline() {
        val text = "First line\nSecond line"
        val result = VoiceTextFilter.extractNextClause(text)
        assertEquals("First line", result?.first)
        assertEquals("Second line", result?.second)
    }

    /** input to what the speaker should say; one row per habit of model text that reads badly aloud. */
    private val speechTable = listOf(
        "Sure \u2014 I can do that." to "Sure, I can do that.",
        "Sure\u2014I can do that." to "Sure, I can do that.",
        "Open the file -- then save it." to "Open the file, then save it.",
        "It takes 5\u201310 minutes." to "It takes 5 to 10 minutes.",
        "Your calendar (the work one) is clear." to "Your calendar, the work one, is clear.",
        "Done (all three)." to "Done, all three.",
        "(Quick note) the build passed." to "Quick note, the build passed.",
        "Rename my_old_file to new_name." to "Rename my old file to new name.",
        "This is _really_ good." to "This is really good.",
        "Great work \uD83C\uDF89 see you soon \u2705" to "Great work see you soon",
        "Tom & Jerry hit 90% of it." to "Tom and Jerry hit 90 percent of it.",
        "Go from A -> B." to "Go from A to B.",
        "See https://example.com/a?b=1 for more." to "See link for more.",
        "Read [the docs](https://x.dev/docs) first." to "Read the docs first.",
        "- first thing\n- second thing\n1. third thing" to "first thing\nsecond thing\nthird thing",
        "## Plan\nDo it." to "Plan\nDo it.",
        "Run `git status` now." to "Run now.",
        "Version 3.14 is out." to "Version 3.14 is out.",
        "Lots   of    space\n\n\nhere." to "Lots of space\nhere.",
        "Nice \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 work" to "Nice work",
        "\u0915\u200D\u0937 \u0915\u200C\u0937" to "\u0915\u200D\u0937 \u0915\u200C\u0937",
        "\u092E\u0947\u0930\u093E_\u0928\u093E\u092E" to "\u092E\u0947\u0930\u093E_\u0928\u093E\u092E",
        "Compute 5 - 3 = 2 now." to "Compute 5 - 3 = 2 now.",
        "Is a < b or b > c?" to "Is a < b or b > c?",
        "Open https://example.com." to "Open link.",
        "Open https://example.com/a?b=1, then close it." to "Open link, then close it.",
        "(see https://x.dev/a) now" to "see link, now",
        "It works [1]." to "It works.",
        "It works [1, 2] and more" to "It works and more",
        "Read [note] first" to "Read note first",
        "a (b (c) d) e" to "a, b, c, d, e",
        "Call (555) 123 please (now" to "Call, 555, 123 please now",
        "" to "",
    )

    @Test
    fun cleanForSpeechTurnsTextHabitsIntoSpeakableWords() {
        for ((input, expected) in speechTable) {
            assertEquals("for: $input", expected, VoiceTextFilter.cleanForSpeech(input))
        }
    }

    @Test
    fun cleanForSpeechIsIdempotentSoPerClausePassesAreHarmless() {
        for ((input, _) in speechTable) {
            val once = VoiceTextFilter.cleanForSpeech(input)
            assertEquals("for: $input", once, VoiceTextFilter.cleanForSpeech(once))
        }
    }
}
