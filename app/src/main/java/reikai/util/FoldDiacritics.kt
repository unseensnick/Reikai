package reikai.util

import java.text.Normalizer

// In kana, Thai or an Indic script a mark makes another letter ("か" and "が"), so those are kept.
private val accents = Regex("""(?<=[\p{IsLatin}\p{IsGreek}\p{IsCyrillic}])\p{Mn}+""")

/**
 * This text with accented letters folded to their base letter ("caída" to "caida") and compatibility
 * forms to plain ones (fullwidth to ASCII, circled digits to digits): one NFKD pass, accents stripped, the rest composed again.
 * What two sites spelling one title differently are matched through.
 */
fun String.foldDiacritics(): String =
    Normalizer.normalize(accents.replace(Normalizer.normalize(this, Normalizer.Form.NFKD), ""), Normalizer.Form.NFC)
