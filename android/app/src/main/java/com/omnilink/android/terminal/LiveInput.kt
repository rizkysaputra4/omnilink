package com.omnilink.android.terminal

/**
 * Turns edits of the phone's input field into keystrokes for the PC.
 *
 * The field starts with invisible [PAD] characters. A keyboard reports nothing when Backspace
 * is pressed in an empty field, but the terminal may well have text to delete (a recalled
 * command, a Tab completion). Deleting padding is that signal. Padding is used up rather than
 * refilled on each press, because replacing the text makes keyboards stop a held Backspace.
 */
object LiveInput {
    private const val PAD_CHAR = '\u200B'
    val PAD = PAD_CHAR.toString().repeat(64)

    /** Keyboards may drop a whole "word" of padding at once; that isn't 64 presses. */
    private const val MAX_PAD_DELETES = 8

    fun strip(field: String) = field.filter { it != PAD_CHAR }

    fun padding(field: String) = field.takeWhile { it == PAD_CHAR }.length

    /** What to send for an edit that turned the field from [before] into [after]. */
    fun keys(before: String, after: String): String {
        var common = before.commonPrefixWith(after).length
        // Never split an emoji's surrogate pair.
        if (common > 0 && before[common - 1].isHighSurrogate()) common--
        val removed = before.substring(common)
        val text = strip(removed)
        val deletes = text.codePointCount(0, text.length) +
            (removed.length - text.length).coerceAtMost(MAX_PAD_DELETES)
        // Backspace must be DEL (0x7F): ConPTY treats BS (0x08) as Ctrl+Backspace.
        return "\u007f".repeat(deletes) + strip(after.substring(common))
    }
}
