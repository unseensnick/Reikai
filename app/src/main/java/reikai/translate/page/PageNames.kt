package reikai.translate.page

import reikai.domain.translate.GlossaryTerm
import reikai.translate.engine.LearnedName
import reikai.translate.page.ReadingVote.bare

/**
 * A series' names as the questions about a raw page list them. What a page holds is not known before it is read, so
 * its read lists them all, and a model copies a listed sentence into boxes it cannot read, where a real name does no
 * such harm: a learned name that reads as a passage is never listed, and stays in the glossary. The lists are in no
 * question's key ([ImageAnswers]), so what they hold asks for nothing again.
 *
 * [learns] while the page's read is asked for the names it meets, which is in no key either.
 */
class PageNames(terms: List<GlossaryTerm>, val learns: Boolean = true) {

    // The user's own first, as the cap cuts from the end
    private val usable = terms.filter {
        it.source.length >= GlossaryTerm.MIN_SOURCE && (it.isUsers || !isPassage(it.source))
    }.sortedByDescending { it.isUsers }

    /** The names the whole page's read is told. */
    val ofPage: List<Pair<String, String>> = listed(usable)

    /**
     * The names a question about one box is told, by what the box was [first] read as, blank for nothing: those it holds,
     * then the rest of the user's own, since the box may hold more than was read.
     */
    fun ofBox(first: String): List<Pair<String, String>> {
        val text = bare(first)
        val (held, others) = usable.partition { bare(it.source) in text }
        return listed(held + others.filter { it.isUsers })
    }

    private fun listed(names: List<GlossaryTerm>) = names.take(MAX_LISTED).map { it.source to it.target }

    companion object {
        // About 1,500 tokens of names beside a page image, which a 16,384-token local model still fits
        private const val MAX_LISTED = 100

        /**
         * Whether [name], met in a page's [texts], is learned: no passage, and where it is the whole of a text, one word of
         * a kind the question asks for (a name called out, an organisation on a sign), or it is a balloon handed back.
         */
        fun isLearnable(name: LearnedName, texts: List<String>): Boolean {
            if (isPassage(name.source)) return false
            val source = ReadingVote.normalized(name.source)
            return texts.none { ReadingVote.normalized(it).contentEquals(source) } ||
                (name.kind in KINDS && name.source.none(Char::isWhitespace))
        }

        /**
         * Whether [source] reads as a sentence or a misread line rather than a name: it holds a sentence's mark, kana
         * running on longer than a name does, or more words than a name where Japanese and Chinese are not spaced.
         */
        fun isPassage(source: String): Boolean = source.any { it in SENTENCE_MARKS } ||
            source.split(BREAKS).any(::isLongKana) ||
            // A name in Latin letters can hold a comma (Mr. Smith, Jr.) and any number of words
            (
                MissedText.hasOriginal(source) &&
                    (',' in source || (!MissedText.isKorean(source) && source.split(SPACES).size > MOST_WORDS))
                )

        // One other letter allowed, as a long vowel mark is often read as 一
        private fun isLongKana(run: String) = run.length > LONGEST_KANA && run.count { it in KANA } >= run.length - 1

        // As AiContract.NAMES asks for them
        private val KINDS = setOf("character", "place", "family", "organisation", "event")

        private const val SENTENCE_MARKS = "!?！？。、，…‥"
        private val BREAKS = Regex("""[^\p{L}\p{M}]+""")
        private val SPACES = Regex("""\s+""")
        private val KANA = '\u3041'..'\u30FF'

        // Measured on 381 names met by page reads and novels: no longer run and no third word was a name but one nickname
        // and one title, where the misread lines ran to 13 and three words
        private const val LONGEST_KANA = 10
        private const val MOST_WORDS = 2
    }
}
