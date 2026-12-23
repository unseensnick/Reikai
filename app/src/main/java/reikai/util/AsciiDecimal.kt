package reikai.util

/**
 * [text] as Kotlin's decimal parsing reads it: every decimal digit in ASCII, any [isDecimalMark] as a point.
 * A locale's own formatting can write another script's digits and the Arabic decimal separator, which
 * `toFloatOrNull` and `toDoubleOrNull` refuse while `isDigit` keeps them, so a field seeded or typed in
 * such a locale reads as invalid without this.
 */
fun asciiDecimal(text: String): String = buildString(text.length) {
    text.forEach { char ->
        val digit = Character.digit(char, 10)
        append(
            when {
                digit >= 0 -> '0' + digit
                isDecimalMark(char) -> '.'
                else -> char
            },
        )
    }
}

/** A point, a comma, or the Arabic decimal separator, each of which a locale writes between whole and fraction. */
fun isDecimalMark(char: Char): Boolean = char == '.' || char == ',' || char == ARABIC_DECIMAL_SEPARATOR

private const val ARABIC_DECIMAL_SEPARATOR = '٫'
