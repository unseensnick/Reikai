package reikai.domain.translate

import reikai.domain.chapter.editDistance
import java.text.Normalizer

/**
 * Whether this and [other] spell one thing: as many words, each near the one in its place in sound or in letters. Two
 * translations of one term may give other parts of a name, or its meaning, and one put for the other would double a
 * surname or a title in the text round it.
 */
internal fun String.isSpelledNear(other: String): Boolean {
    val (own, its) = split(SPACES) to other.split(SPACES)
    return own.size == its.size && own.zip(its).all { (word, by) -> word.isNear(by) }
}

private fun String.isNear(other: String): Boolean {
    // A part added ("Tanaka-san") is no spelling, where a letter more ("Leona") is one
    if (isPartAdded(other) || other.isPartAdded(this)) return false
    val (own, its) = letters() to other.letters()
    val sound = own.consonants()
    return (sound.isNotEmpty() && sound == its.consonants()) ||
        editDistance(own, its) * 3 <= maxOf(own.length, its.length)
}

private fun String.isPartAdded(word: String) = length > word.length &&
    (
        (startsWith(word, ignoreCase = true) && !this[word.length].isLetter()) ||
            (endsWith(word, ignoreCase = true) && !this[length - word.length - 1].isLetter())
        )

private fun String.letters() = Normalizer.normalize(this, Normalizer.Form.NFD).lowercase().filter(Char::isLetter)

// The consonants one sound is written with taken for one, and vowels, where romanisations differ most, left out
private fun String.consonants() = replace("ch", "s").filterNot { it in "aeiouywh" }
    .map { letter -> ALIKE.firstOrNull { letter in it }?.first() ?: letter }
    .fold("") { said, letter -> if (said.lastOrNull() == letter) said else said + letter }

private val ALIKE = listOf("rl", "kgcq", "td", "pb", "sjz")
private val SPACES = Regex("\\s+")
