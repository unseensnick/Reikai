package reikai.novel.export

/**
 * [css] with every address [isWeb] accepts replaced by `none`: a `url(...)`, and any quoted string, since
 * `image-set()`, `src()` and `@import` load a bare one. Read a token at a time, as a CSS parser does, because
 * an escape can spell any letter of an address or of `url`, and a quote or a bracket inside a comment or a
 * string ends nothing.
 */
internal fun withoutWebAddresses(css: String, isWeb: (String) -> Boolean): String {
    val out = StringBuilder(css.length)
    val reader = CssReader(css)
    while (!reader.atEnd) {
        val start = reader.at
        val address = reader.nextAddress()
        if (address != null && isWeb(address)) out.append("none") else out.append(css, start, reader.at)
    }
    return out.toString()
}

private class CssReader(private val css: String) {
    var at = 0
        private set
    val atEnd get() = at >= css.length

    /** Steps over the next token, answering what it names where it is one a style can load. */
    fun nextAddress(): String? = when {
        css.startsWith("/*", at) -> {
            at = css.indexOf("*/", at + 2).let { if (it < 0) css.length else it + 2 }
            null
        }
        // Its own token, so the dashes start no name and a `url(` right after it is one.
        css.startsWith("<!--", at) -> {
            at += 4
            null
        }
        css[at] in QUOTES -> string()
        startsName() -> if (name().equals("url", ignoreCase = true) && !atEnd && css[at] == '(') url() else null
        else -> {
            at++
            null
        }
    }

    // A hash or an at-keyword takes its sign with it, since `#url(` calls nothing.
    private fun startsName() = isNameChar(css[at]) || css[at] in "#@" || startsEscape()

    private fun startsEscape() = css[at] == '\\' && css.getOrNull(at + 1).let { it != null && it !in NEWLINES }

    private fun name() = buildString {
        if (css[at] in "#@") append(css[at++])
        while (!atEnd) {
            when {
                isNameChar(css[at]) -> append(css[at++])
                startsEscape() -> appendCodePoint(escape())
                else -> break
            }
        }
    }

    private fun url(): String {
        at++
        skipSpace()
        if (!atEnd && css[at] in QUOTES) {
            val address = string()
            skipSpace()
            if (!atEnd && css[at] == ')') at++
            return address
        }
        return buildString {
            while (!atEnd && css[at] != ')') if (css[at] == '\\') appendCodePoint(escape()) else append(css[at++])
            if (!atEnd) at++
        }
    }

    /** A line break ends a string unclosed; an escaped one is left out of it. */
    private fun string(): String {
        val quote = css[at++]
        return buildString {
            while (!atEnd && css[at] != quote && css[at] !in NEWLINES) {
                when {
                    css[at] != '\\' -> append(css[at++])
                    startsEscape() -> appendCodePoint(escape())
                    else -> {
                        at++
                        skipNewline()
                    }
                }
            }
            if (!atEnd && css[at] == quote) at++
        }
    }

    /** A backslash and up to six hex digits with one space after them, or a backslash and the character itself. */
    private fun escape(): Int {
        at++
        if (atEnd) return REPLACEMENT
        val digits = css.substring(at, minOf(at + 6, css.length)).takeWhile { it in HEX }
        if (digits.isEmpty()) return css.codePointAt(at).also { at += Character.charCount(it) }
        at += digits.length
        if (!atEnd && css[at] in " \t") at++ else skipNewline()
        return digits.toInt(16).takeIf(Character::isValidCodePoint) ?: REPLACEMENT
    }

    private fun skipSpace() {
        while (!atEnd && (css[at] in " \t" || css[at] in NEWLINES)) at++
    }

    private fun skipNewline() {
        if (css.startsWith("\r\n", at)) {
            at += 2
        } else if (!atEnd && css[at] in NEWLINES) {
            at++
        }
    }

    private fun isNameChar(char: Char) =
        char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char == '-' || char == '_' || char.code >= 0x80
}

private const val QUOTES = "\"'"
private const val NEWLINES = "\n\r\u000C"
private const val HEX = "0123456789abcdefABCDEF"
private const val REPLACEMENT = 0xFFFD
