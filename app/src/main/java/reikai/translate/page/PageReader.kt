package reikai.translate.page

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import reikai.translate.SoundMarks
import reikai.translate.TargetScripts
import reikai.translate.engine.AiContract
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.LearnedName
import reikai.translate.engine.stringOrNull
import reikai.translate.page.ReadingVote.bare
import reikai.translate.page.ReadingVote.originals
import reikai.translate.page.image.Box
import reikai.translate.page.image.TextBlock
import reikai.translate.page.image.TextBlocks
import kotlin.math.max
import kotlin.math.min

/** A rectangle as fractions of a page's width and height, so it holds at any resolution the page is decoded at. */
@Serializable
data class PageBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    /** This box in the pixels of a [width] by [height] page. */
    fun inPixels(width: Int, height: Int) =
        Box((left * width).toInt(), (top * height).toInt(), (right * width).toInt(), (bottom * height).toInt())
}

/** This pixel box as fractions of a [width] by [height] page. */
fun Box.onPage(width: Int, height: Int) =
    PageBox(left.toFloat() / width, top.toFloat() / height, right.toFloat() / width, bottom.toFloat() / height)

/**
 * One region of lettering on a page: where the original text is ([box]), what it says, what to letter there (its
 * translation, or the English already over it), and where all its lettering is, the original and any English over it
 * ([letterBox], from an overlaid page's close-up read). [drawing] marks lettering drawn into the scene (a sign, a
 * logo), which stays as drawn with its English in a note beside it; [whole] marks a box read round all of its text
 * where the detector found only part, which the erase keeps whole. False is left out of a read record, so an older
 * record reads as before.
 */
@Serializable
data class PageRegion(
    val box: PageBox,
    val original: String,
    val lettering: String,
    val letterBox: PageBox?,
    val drawing: Boolean = false,
    val whole: Boolean = false,
    /**
     * What the numbered read answered the region as; null where no read answered it (the phone's and the led readers
     * but for a [foundEmpty] spot, text outside every block given no kind, an overlaid page, a record kept before kinds
     * were), which a record leaves out.
     */
    val kind: RegionKind? = null,
    /**
     * Text no read has answered: it is left as drawn and counts as unanswered, so Retry asks. A record holds one only
     * of a kind left as drawn, asked once that kind is lettered.
     */
    val unread: Boolean = false,
    /**
     * Its [lettering] is words an earlier read alone gave its sound marks, taken from what is kept: nothing more is
     * asked about it, neither a check of its reading nor a shorter line.
     */
    val keptWords: Boolean = false,
    /**
     * Text the page read gave no English, whose own read then answered that its box holds none ([RegionReply.isBlank]):
     * one of the two is wrong, so it is left as drawn, but nothing more is asked about it and it holds no page back.
     * Also a led block its reader answered in words of no original script, its original then blank.
     */
    val foundEmpty: Boolean = false,
    /**
     * An older reading's line in the place of a [foundEmpty] spot ([HeldText]): it takes no line of a newer reading's
     * place across a page break ([Seams.own]), and its shorter English is the one paid for with it ([ShorterLines]).
     */
    val carried: Boolean = false,
    /**
     * The shorter English its engine gave for [lettering], paid for as the page was first drawn, which any later draw
     * letters where that is cramped. Null is left out of a record.
     */
    val shorter: String? = null,
)

/**
 * The kinds of lettering a page's numbered read answers a block as, besides none. Stored by name in a page's record:
 * a renamed or removed name makes a kept record unreadable, so its page is read and paid for again.
 */
enum class RegionKind {
    SPEECH,
    CAPTION,
    SFX,
    SIGN,
    ;

    companion object {
        /** The kinds [names] name; a name no kind has, such as one removed since it was stored, is skipped. */
        fun named(names: Collection<String>): Set<RegionKind> = entries.filterTo(HashSet()) { it.name in names }

        /** [kinds] as a series stores them: their names comma-joined in declaration order, empty for none. */
        fun stored(kinds: Set<RegionKind>): String = entries.filter { it in kinds }.joinToString(",") { it.name }

        /** What a region at [box] no read gave a kind is taken for: speech in one of the detected [bubbles], else a sound. */
        fun at(box: Box, bubbles: List<Box>): RegionKind {
            val inBubble = bubbles.any { it.holds((box.left + box.right) / 2, (box.top + box.bottom) / 2) }
            return if (inBubble) SPEECH else SFX
        }

        fun ofStored(stored: String): Set<RegionKind> = named(stored.split(','))
    }
}

/** A JPEG of the page, whole or a part, and the size it was encoded at, which pixel boxes are given in. */
class EncodedImage(val jpeg: ByteArray, val width: Int, val height: Int)

/** The page a reader looks at, kept apart from Android's bitmap so the reader's rules run on the JVM. */
interface PageImage {
    val width: Int
    val height: Int
    val bounds: Box get() = Box(0, 0, width, height)

    /** The whole page, scaled so its long side is at most [maxSide] and its area at most [maxPixels]. */
    fun whole(maxSide: Int, maxPixels: Int): EncodedImage

    /**
     * The whole page scaled as [whole] scales it, each of [boxes] (page pixels) outlined in red and numbered from 1
     * beside it, the labels sized for the image sent.
     */
    fun numbered(boxes: List<Box>, maxSide: Int, maxPixels: Int): EncodedImage

    /**
     * A part of the page at full resolution, in its pixels, scaled so its long side is [longSide], with [outlines]
     * (page pixels) drawn on it before it is scaled: the first in red, the next in blue.
     */
    fun part(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        longSide: Int,
        outlines: List<Box> = emptyList(),
    ): EncodedImage
}

enum class PageMode {
    /** A page in its original language, to translate. */
    RAW,

    /** A scanlated page whose English was lettered over the original text without erasing it. */
    OVERLAID,
}

/**
 * Reads a manga page with an engine that looks at images. A raw page is read in one request: the phone's text blocks
 * numbered on the whole page, each answered with its text and translation, blocks holding one sentence joined, and
 * text outside every block listed with its own box. An overlaid page is read whole, then a close-up of each region
 * boxes all its lettering, since the whole page shrunk to the model's size blurs tangled lettering; its lettering
 * stays the first read's, since on a degraded crop the close-up can invent a sentence.
 */
class PageReader(
    private val engine: ImageQuestions,
    /** The text detector's lines on the page, in its pixels. */
    private val textLines: () -> List<Box>,
    /** Those lines grouped into blocks read as one ([TextBlocks]), in reading order; worked out only for a raw page. */
    private val textBlocks: () -> List<TextBlock>,
    /** The series' names as known now, which each of a raw page's questions is told to spell as given. */
    private val names: suspend () -> PageNames = { PageNames(emptyList()) },
    /** Where the names a raw page's read meets go, with the texts it answered and the names told; null to learn none. */
    private val learn: (suspend (List<LearnedName>, List<String>, Set<String>) -> Unit)? = null,
    /** The target language's code, which a region's answer is judged against ([RegionAnswer]). */
    private val to: String,
    /** The user's own instructions for the translations, told with the names in every question that translates. */
    private val instructions: String = "",
    /** The page's detected bubbles, in its pixels. */
    private val bubbles: List<Box> = emptyList(),
) {

    /**
     * The box in pixels each drawing was last read whole from ([wholeDrawings]), by its box on the page: turned back
     * from its fractions it can come out a pixel short, another crop, which would be paid for as another question.
     */
    internal val wholeBoxes = mutableMapOf<PageBox, Box>()

    // Every question after the page's own read, which has answered what they ask about already
    internal val second = SecondReadings(engine)

    // The user's own instructions, before a question's answer is set out, as a novel's prompt comes before its contract
    private val guide get() = ReadingCheck.guided(instructions)

    // Left without an answer, or with original letters the target is not written in, so worth a read alone
    private fun unanswered(region: PageRegion) =
        RegionAnswer.judge(region.original, region.lettering, to) == RegionAnswer.UNANSWERED

    // Whether [region] is shown whatever a further question replies: English that only holds some original letters still
    // earns a read alone, but was paid for and is lettered
    private fun stands(region: PageRegion) = !MissedText.unanswered(region, to)

    // A model sampling its answer can garble one; asked again, it usually answers whole. One [read] makes nothing of is
    // not kept, so Retry asks afresh rather than replaying it
    private suspend fun <T : Any> readTwice(sent: EncodedImage, prompt: String, read: (String) -> T?): T =
        engine.readAboutImage(sent.jpeg, prompt, read)
            ?: engine.readAboutImage(sent.jpeg, prompt, read)
            ?: throw engine.whyUnanswered(sent.jpeg, prompt)

    /** [page]'s regions, the page in [from] (the series' language, Japanese when unknown). */
    suspend fun read(page: PageImage, mode: PageMode, from: String, targetLanguage: String): List<PageRegion> {
        if (mode == PageMode.RAW) return readNumbered(page, from, targetLanguage)
        val sent = page.whole(WHOLE_SIDE, WHOLE_PIXELS)
        val regionsOf = { reply: String -> AiContract.answerObjectOrNull(reply, regionList)?.let(::regionsIn) }
        val answer = readTwice(sent, wholePrompt(sent), regionsOf)
        val lines = textLines()
        val read = answer.mapNotNull { (it as? JsonObject)?.region(sent) }
        // Before anything is asked about them, so an invented region costs no further request
        val regions = MissedText.withoutInvented(read, lines, page.width, page.height)
        return withSideNotes(page, regions.map { if (it.lettering.isBlank()) it else closeUp(page, it) })
    }

    /**
     * A raw page's regions from one numbered read, its blocks joined as [joined] rules, and a box answered as no text
     * gone; where the page is in an original script ([MissedText]), text with none of it (a lone "!!", English already
     * lettered) stays as lettered. A region left untranslated, or left blank there (each block of a refused join), is
     * read once more alone; what is still unanswered after is the caller's, asked again on Retry. Every block the read
     * found text in ends as a region or settled as holding none, and every answer paid for is lettered: a refused join's
     * own stands beside its blocks' where one of them has none ([joinedAnswer]).
     */
    private suspend fun readNumbered(page: PageImage, from: String, target: String): List<PageRegion> {
        val w = page.width
        val h = page.height
        val blocks = textBlocks()
        // An engine answering in pixels answers in the image it scaled to, so it is sent no larger than that
        val sent = if (engine.boxes == BoxStyle.PIXELS) {
            page.numbered(blocks.map { it.box }, WHOLE_SIDE, WHOLE_PIXELS)
        } else {
            page.numbered(blocks.map { it.box }, NUMBERED_SIDE, NUMBERED_PIXELS)
        }
        val listed = names()
        val learned = learn?.takeIf { listed.learns }
        val answer = readTwice(sent, numberedPrompt(target, sent, listed, learned != null), ::numberedAnswer)
        if (learned != null) {
            val texts = ((answer["boxes"] as JsonArray) + (answer["outside"] as? JsonArray).orEmpty())
                .mapNotNull { (it as? JsonObject)?.text("text")?.takeIf(String::isNotBlank) }
            learned(AiContract.learnedNames(answer, texts.joinToString("\n")), texts, listed.ofPage.toMap().keys)
        }
        val answers = (answer["boxes"] as JsonArray).mapNotNull { it as? JsonObject }
            .mapNotNull { a -> a.number("n")?.let { it - 1 to a } }
            .filter { (i, _) -> i in blocks.indices }
            .distinctBy { it.first }
            .toMap()
        val written = MissedText.isWrittenInOriginal(from)
        val pageGlyph = TextBlocks.glyphOf(blocks.flatMap { it.lines })
        val speechGlyph = TextBlocks.speechGlyphOf(blocks.flatMap { it.lines })
        val joins = joined(blocks, answers, 2 * pageGlyph, splitsBubbles = written)
        val inJoins = joins.flatMapTo(HashSet()) { it.blocks }

        // What the page read answered for [ids], joined
        fun answered(ids: List<Int>): PageRegion {
            val own = ids.map { blocks[it] }
            val parts = ids.mapNotNull { answers[it] }.filter {
                it.text("text").isNotBlank() ||
                    soundUntranscribed(it)
            }
            // A partner can repeat its own part of the text the first box answered whole, to the letter: both texts come
            // from one reply, so one that differs is a line of its own
            // A part with no text written out holds every other's blank text, so it cannot stand for them all
            val whole = parts.filter { it.text("text").isNotBlank() }
                .firstOrNull { p -> parts.all { holds(p.text("text"), it.text("text")) } }
            val used = whole?.let(::listOf) ?: parts
            val original = used.joinToString("") { it.text("text").trim() }
            return PageRegion(
                Box.around(own.map { it.box }).onPage(w, h),
                original,
                used.map { it.text("translation").trim() }.filter { it.isNotEmpty() }.joinToString(" "),
                letterBox = null,
                // A logo or a title drawn large on the art reads as a caption as often as a sign; text in a bubble, one
                // the detector found or one walled in by light paper, is a balloon's however it is answered
                drawing = used.any { it.text("kind") == SIGN || it.text("kind") == CAPTION } &&
                    own.none { b -> b.bubble != null || b.balloon != null } &&
                    isDrawn(original, own.flatMap { it.lines }, speechGlyph),
                // The kind of the answers whose text it keeps; for a join answered blank, its blocks' own
                kind = kindOf(used.ifEmpty { ids.mapNotNull { answers[it] } }),
            )
        }
        val read = joins.map { join ->
            val own = join.blocks.map { blocks[it] }
            val glyph = TextBlocks.glyphOf(own.flatMap { it.lines })
            // Every other block but one the model answered as no text, which can be another glyph of this same lettering;
            // one read alone later (answered blank of another kind, or in a bubble no answer read) would be lettered twice
            val others = blocks.filterIndexed { i, _ ->
                i !in join.blocks && (i in inJoins || answers[i]?.text("kind") != NO_TEXT)
            }.map { it.box }
            // A refused join's first box answered for the whole bubble, so each block is read alone for its own part
            val onArt = own.none { it.bubble != null || it.balloon != null }
            val region = answered(join.blocks).let {
                if (join.refused == null) it else it.copy(original = "", lettering = "", drawing = false)
            }
            // Left out is no verdict: only a listed block or a detected bubble left out is read at all ([joined])
            val found = join.blocks.any { answers[it]?.text("kind") != NO_TEXT }
            Read(region, glyph, others, onArt, join.refused, join.blocks.first(), found)
        }
        // The model can answer a block the detector found over the art with a neighbour's whole text (懇請 lettered
        // twice): a copy, in a box far too short for it, of a region whose box holds that text goes before anything
        // more is asked about it, so the art under it is not erased, unless nothing says it in the end ([isUnsaid])
        val copies = read.mapNotNull { r ->
            val of = read.filter { o ->
                o !== r && isCopy(r.region.original, o.region.original) && !holdsLittle(o.region, o.glyph, w, h)
            }
            Copy(r.region, of.map { it.region.box }).takeIf { of.isNotEmpty() && holdsLittle(r.region, r.glyph, w, h) }
        }
        val kept = read.filterNot { r -> copies.any { it.region === r.region } }
        // Where both boxes could hold it, or neither, each copy is read alone, else only the one too short for it, and
        // keeps what it reads there: nothing over texture the detector took for text, its own text over a sound effect
        // the model gave a neighbour's, the same line where it is lettered twice. A block over the art can be answered
        // with a bubble's text misread past the ratio's reach (アレアレ, then names the balloon never had, on a girl's leg
        // beside it): sharing a run of it, it is read alone too
        // The page's own scripts as its read wrote them, not the series' language: a Korean series on Detect is planned
        // as Japanese
        val pageScripts = read.flatMap { TargetScripts.originalsOf(it.region.original) }.toSet()
        // Every region read alone under the alone question, so a re-read never asks it again; a mark read asks another
        // question, so a sound effect it left unanswered still takes its own answer
        val askedAlone = mutableSetOf<PageRegion>()
        fun copiedFrom(r: Read): List<Read> {
            val others = kept.filter { o ->
                o !== r && (holdsLittle(r.region, r.glyph, w, h) || !holdsLittle(o.region, o.glyph, w, h))
            }
            return others.filter { repeats(r.region.original, it.region.original) }.ifEmpty {
                others.filter { r.onArt && !it.onArt && sharesRun(r.region.original, it.region.original) }
            }
        }
        // Each copy, with the boxes whose text it copies
        val copied = if (written) {
            kept.associateWith(::copiedFrom).filterValues { it.isNotEmpty() }
        } else {
            emptyMap()
        }
        val settled = kept.map { r ->
            val region = if (r in copied) {
                confirmed(page, r.region, 2 * pageGlyph, target, keepsOwn = false)?.also { askedAlone += it }
            } else {
                r.region
            }
            val whole = region?.let { if (written) wholeText(page, it, r.glyph, r.others) else it }
                ?.also { if (region in askedAlone) askedAlone += it }
            // A mark over the art answered as a few characters (느~ on a squiggle, ハーッ on a sound effect's strokes) is
            // read alone, asked to answer a mark as nothing
            // A copy read alone already answered for its own box, short or not
            if (whole != null && written && r !in copied && r.onArt && MissedText.isLettering(whole.original) &&
                isShort(whole.original)
            ) {
                markChecked(page, whole, 2 * pageGlyph, pageScripts, target)
            } else {
                whole
            }
        }.toMutableList()
        // Every copy read as nothing, one keeps the page's answer, which was paid for: a bubble's before one on the art.
        // One another copy read more of its own round (アレアレ, then other names) is that copy's; a run it shares with any
        // other box on the page says nothing of it
        kept.withIndex().sortedBy { it.value.onArt }.forEach { (i, r) ->
            val from = copied[r] ?: return@forEach
            // One with no English says nothing in its place
            val said = kept.indices.filter { kept[it] in from }
                .mapNotNull { settled[it]?.takeIf { copy -> copy.lettering.isNotBlank() }?.original }
                .any { repeats(r.region.original, it) || sharesRun(r.region.original, it) }
            if (settled[i] == null && r.region.lettering.isNotBlank() && !said) settled[i] = r.region
        }
        val numbered = settled.filterNotNull()
        val outside = (answer["outside"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { o ->
            val box = o.boxIn(sent) ?: return@mapNotNull null
            val px = box.inPixels(w, h)
            val kind = kindOf(listOf(o))
            // A sign outside every block is most often a title drawn into the art (a series' logo): drawn lettering, but
            // not in a bubble, whose text is a balloon's however it is answered
            val inBubble = Box.smallestHolding(bubbles, (px.left + px.right) / 2, (px.top + px.bottom) / 2) != null
            val drawn = kind == RegionKind.SIGN && !inBubble && characters(o.text("text")) >= DRAWN_CHARACTERS
            // The model lists boxed text here again at times, and a stretch of art with no text in it
            PageRegion(box, o.text("text").trim(), o.text("translation").trim(), null, drawn, kind = kind).takeIf {
                (it.original.isNotBlank() || it.lettering.isNotBlank()) && blocks.none { b -> b.box.overlaps(px) }
            }
        }
        // The model can list a bubble's text a second time outside the boxes (懇請 for 籲請), boxed over the art, or
        // invent one over a mark (a squiggle read as 끄응): a copy goes, and the rest are read again alone from
        // their own box, where an invented one reads as nothing. A short one is only read again: a sound effect drawn
        // twice, one copy boxed, is no copy of a block's text
        val (listedAgain, unrepeated) = outside.distinct().partition { o ->
            numbered.any { isCopy(o.original, it.original) }
        }
        val checkable = unrepeated.filter { written && MissedText.isLettering(it.original) }
        // Past the cap a text keeps the page's own answer, and nothing below asks about it either. One with no answer
        // goes, as the draw waits for every region's and this one would never get one, on Retry either
        val unchecked = checkable.sortedByDescending { it.box.inPixels(w, h).area }.drop(MAX_OUTSIDE).toSet()
        val confirmed = unrepeated.mapNotNull { o ->
            when (o) {
                in unchecked -> o.takeUnless { MissedText.unanswered(it, to) }
                in checkable -> confirmed(page, o, 2 * pageGlyph, target, pageScripts = pageScripts)
                    ?.takeUnless { isMark(it) && MissedText.unanswered(it, to) }
                else -> o
            }
        }
        // A region read alone already is not asked the same again, which would pay twice for one answer
        askedAlone += confirmed.filter { written && MissedText.isLettering(it.original) }
        val readAlone = (numbered + confirmed).map { region ->
            // A block answered blank is most often a join's partner, the join refused, its text given to the first box
            val blank = region.original.isBlank() && region.lettering.isBlank()
            // A detected block's sound effect given English with no text is read alone once, as a blank one is, so a
            // mark labelled one meets the same checks; one the read alone writes nothing for keeps its English. Not a
            // box the model gave outside every block, which can sit on bare art
            val untranscribed = soundUntranscribed(region) && numbered.any { it === region }
            val source = read.firstOrNull { it.region === region }
            // Its punctuation answers a bubble of sound marks no answer in words was kept for; over the art a stroke is
            // read as one, so it is asked about
            val marks = source?.onArt == false && SoundMarks.answerTo(region.original, to) != null
            // A blank block on a page in Latin letters cannot be read alone into text the re-read would keep
            val asked = (((blank || untranscribed) && written) || (unanswered(region) && !marks)) &&
                region !in askedAlone
            val refused = source?.refused
            val found = source?.found == true
            // Answered as no text, or as a stroke over the art: nothing but text of its own makes it any
            val noise = if (blank) !found else source?.onArt == true && isMark(region)

            // A bubble of long vowel marks (ーー!) is lettering drawn in the original still, so it keeps its English
            // and is erased under it; handed back as it was, the erase leaves it as drawn
            fun isNoText(own: PageRegion, readAlone: Boolean) =
                (noise && MissedText.unanswered(own, to)) ||
                    (readAlone && isForeignMark(own.original, pageScripts)) ||
                    (own.original.isBlank() && own.lettering.isBlank()) ||
                    (written && !MissedText.isLettering(own.original) && !(untranscribed && soundUntranscribed(own)))
            val alone = if (asked) reread(page, region, 2 * pageGlyph, target, noise) else null
            val words = if (marks && unanswered(region)) keptWords(page, region, 2 * pageGlyph, target) else null
            val own = when {
                alone?.settled == true -> alone.region
                // Its original stays the page's, or what reads it later could ask about it again
                words != null && !isNoText(words, readAlone = true) ->
                    region.copy(lettering = words.lettering, keptWords = true)
                else -> region
            }
            val kept = own?.takeUnless { isNoText(it, asked) }
            // Asked and unsettled, a block found to hold text, by the page read or its own, keeps its place unanswered,
            // or its text would go unseen
            val unread = region.copy(original = alone?.heard.orEmpty(), unread = true)
                .takeIf { blank && kept == null && alone?.settled == false && (found || alone.heard != null) }
            Piece(
                region,
                kept,
                blank || untranscribed,
                refused,
                source?.block,
                alone?.madeOut == true,
                unread,
                alone?.heard.orEmpty(),
            )
        }
        val translated = answers.filterValues {
            it.text("translation").isNotBlank()
        }.mapValues { it.value.text("text") }
        val wholes = readAlone.mapNotNull { it.refused }.distinct().associateWith { answered(it.blocks) }
            .filterValues {
                it.lettering.isNotBlank() && !unanswered(it) &&
                    (!written || MissedText.isLettering(it.original) || soundUntranscribed(it))
            }
        val pieces = readAlone.map { piece ->
            val short = wholes[piece.refused]?.let { leftOut(piece, it, translated) } ?: return@map piece
            // Read alone as garbled, or as the same text with no English, it keeps the page's answer, which was paid for
            val agrees = if (piece.heard.isEmpty()) !piece.settled else isSameAnswer(piece.heard, short)
            val keeps = piece.region == null && agrees
            if (keeps) piece.apart(answered(listOf(piece.block!!))) else piece.apart()
        }
        val standing = wholes.mapNotNull { (refused, whole) ->
            joinedAnswer(refused, whole, pieces, translated, page.bounds, written)
        }
        val regions = pieces.mapNotNull { piece ->
            val answer = standing.firstOrNull { piece in it.covers || piece === it.at }
            when {
                answer == null -> piece.region?.let { it to piece.blank }
                piece === answer.at -> answer.region?.let { it to false }
                else -> null
            }
        }
        val joinAnswers = standing.mapNotNull { it.region }
        // A question cut off leaves the page unfinished already, lettered from what it has
        val unread = pieces.takeIf { second.cutOff == null }.orEmpty()
            .filter { standing.none { answer -> it in answer.covers } }
            .mapNotNull { it.unread }
        // Strokes of stylised lettering the detector boxed apart, read alone, come back as junk (アハ on a logo, 渡
        // under a title) or as the whole text again: a block answered blank goes where it reads as a few characters
        // with its box mostly inside another region's, or as the text of a region its box meets (the first of two
        // such blocks stays), near enough only where mostly inside: beside it, one character apart is another line
        val strokesGone = regions.filterIndexed { i, (r, blank) ->
            val box = r.box.inPixels(w, h)
            !blank || regions.withIndex().none { (j, other) ->
                val (o, alsoBlank) = other
                val at = o.box.inPixels(w, h)
                j != i && (
                    (box.shareIn(at) > FRAGMENT_INSIDE && isShort(r.original)) ||
                        (
                            o.lettering.isNotBlank() && (!alsoBlank || j < i) && box.overlaps(at) &&
                                (
                                    isCopy(r.original, o.original) ||
                                        (box.shareIn(at) > FRAGMENT_INSIDE && repeats(r.original, o.original))
                                    )
                            )
                    )
            }
        }
        // A caption the page read gave a far block (texture under it) that a block answered blank then reads alone as
        // its own, or holds whole beside its own part (a far bubble listed with it): the far block is read alone too,
        // and keeps what it reads there, most often nothing
        val copiesRead = strokesGone.mapNotNull { (r, blank) ->
            val others = strokesGone.map { it.first }.filter { it !== r }
            val copied = !blank && strokesGone.any { (o, oBlank) ->
                oBlank && o !== r && (repeats(r.original, o.original) || holdsAll(r.original, o.original))
            }
            // A refused join's blocks were each read alone already
            if (written && copied && r !in unchecked && joinAnswers.none { it === r }) {
                // Read as nothing, it goes only where the others say all of it, or an answer paid for would go with it
                confirmed(page, r, 2 * pageGlyph, target, keepsOwn = false)
                    ?: r.takeUnless {
                        isSaid(r.original, others.filter { it.lettering.isNotBlank() }.map { it.original })
                    }
            } else {
                r
            }
        }

        // A sign on the art whose box holds its characters at far less than the page's glyph: small print drawn into the
        // scene (a poster's slogan, a label on a vehicle), left as drawn and its English a note, as a sign drawn large is.
        // Its box, not its lines: a stylised title the detector found a thin stroke of is boxed round all of it by now
        fun asPrint(r: PageRegion): PageRegion {
            val px = r.box.inPixels(w, h)
            val own = blocks.indices.filter { blocks[it].box.shareIn(px) > SMALL_INSIDE }
            val small = own.isNotEmpty() &&
                own.all {
                    answers[it]?.text("kind") == SIGN && blocks[it].bubble == null &&
                        blocks[it].balloon == null
                } &&
                characters(r.original) >= DRAWN_CHARACTERS &&
                px.area < SMALL_AREA * characters(r.original) * speechGlyph * speechGlyph
            return if (small) r.copy(drawing = true) else r
        }
        val marked = if (written) copiesRead.map(::asPrint) else copiesRead
        // Only text in the scripts a whole reading can answer with: a page in Latin letters could never keep one
        val said = (if (written) wholeDrawings(page, marked, target, unchecked) else marked).toMutableList()
        // With every read alone in, a copy goes where its text has English, its own answer paid for else: one on a block
        // first, as text from outside the boxes is read alone, held to its cap
        copies.forEach { if (isUnsaid(it, said, w, h)) said += if (written) asPrint(it.region) else it.region }
        var left = MAX_OUTSIDE - checkable.size
        for (o in listedAgain) {
            // In no script of the page's, neither asked about nor lettered, as any other region is not
            if (written && !MissedText.isLettering(o.original)) continue
            val copy = Copy(o, numbered.filter { isCopy(o.original, it.original) }.map { it.box })
            if (!isUnsaid(copy, said, w, h)) continue
            val own = if (written && left-- > 0) confirmed(page, o, 2 * pageGlyph, target) else o
            own?.let { said += if (written) asPrint(it) else it }
        }
        return said + unread
    }

    /**
     * [region] with its box round all of its text where its blocks hold far less of it than its original's characters
     * need at [glyph] (stylised lettering the detector found a glyph of): asked from a crop that much wider each way
     * ([boxedWhole]), the part found boxed in red. As it was where that read gives no box, a box that leaves out the part found or
     * one over [others], another block's text (the model boxed a neighbour).
     */
    private suspend fun wholeText(page: PageImage, region: PageRegion, glyph: Int, others: List<Box>): PageRegion {
        val chars = MissedText.glyphsOf(region.original)
        val w = page.width
        val h = page.height
        val box = region.box.inPixels(w, h)
        if (!holdsLittle(region, glyph, w, h)) return region
        // The wider box first, then the first one, so a wider one over a neighbour leaves a good first one standing
        fun fits(found: Box) = found.holdsMost(box) && others.none { it.overlaps(found) }
        val (found) = boxedWhole(page, region, chars * glyph, ::fits) { wholeTextPrompt(it, region.original) }
            .firstOrNull() ?: return region
        return region.copy(box = found.onPage(w, h), whole = true)
    }

    /**
     * The boxes the model gives round all of [region]'s text that [fits], asked by [prompt] from a crop [reach] wider
     * each way, each with the answer it came in; asked once more three times as wide where that box runs to an edge of
     * the crop short of the page's, since the glyph found can be far smaller than the lettering's (a title's stroke), so
     * the text runs on past the first crop. The wider box comes first; none where the model gives none that fits.
     */
    private suspend fun boxedWhole(
        page: PageImage,
        region: PageRegion,
        reach: Int,
        fits: (Box) -> Boolean,
        again: Boolean = true,
        prompt: suspend (EncodedImage) -> String,
    ): List<Pair<Box, JsonObject>> {
        val w = page.width
        val h = page.height
        val box = region.box.inPixels(w, h)
        val (cx0, cy0, cx1, cy1) = box.grown(reach, within = page.bounds)
        val crop = page.part(cx0, cy0, cx1, cy1, CROP_SIDE, outlines = listOf(box))
        val cw = cx1 - cx0
        val ch = cy1 - cy0
        fun onPage(inCrop: PageBox) = Box(
            cx0 + (inCrop.left * cw).toInt(),
            cy0 + (inCrop.top * ch).toInt(),
            cx0 + (inCrop.right * cw).toInt(),
            cy0 + (inCrop.bottom * ch).toInt(),
        )

        // Runs to an edge of the crop, so a wider one is asked about, whatever this box is worth itself
        fun leadsWider(found: Box) = again && (
            (cx0 > 0 && found.left <= cx0 + HOLD) || (cy0 > 0 && found.top <= cy0 + HOLD) ||
                (cx1 < w && found.right >= cx1 - HOLD) || (cy1 < h && found.bottom >= cy1 - HOLD)
            )
        val own = second.refined(crop.jpeg, prompt(crop), stands(region)) { reply ->
            AiContract.answerObjectOrNull(reply)
                ?.let { answer -> answer.boxIn(crop)?.let { onPage(it) to answer } }
                ?.takeIf { (found) -> fits(found) || leadsWider(found) }
        } ?: return emptyList()
        val wider = if (leadsWider(own.first)) {
            boxedWhole(page, region, WIDER * reach, fits, again = false, prompt)
        } else {
            emptyList()
        }
        return wider + listOf(own).filter { (found) -> fits(found) }
    }

    /**
     * [regions] with each read as drawn read again whole, since the detector can box stylised lettering only in part
     * and every later read of that box reads only that part: the model boxes all of it from a wider crop, and that box
     * is read from a close crop of it. Kept where the box holds the region's, crosses no other region's text (one inside
     * it whose text the whole reading holds is a part, and goes) and reads at least as many characters. Why, and the
     * cases: manga-page-translation.md, "Lettering drawn into the scene". One [unchecked] costs no request.
     */
    private suspend fun wholeDrawings(
        page: PageImage,
        regions: List<PageRegion>,
        target: String,
        unchecked: Set<PageRegion>,
    ): List<PageRegion> {
        val w = page.width
        val h = page.height
        var read = regions
        for (region in regions.filter { it.drawing && it !in unchecked }) {
            // A drawing an earlier one's whole reading took in is that lettering already
            if (read.none { it === region }) continue
            val box = region.box.inPixels(w, h)
            val others = read.filter { it !== region }

            // A box partly over another region's text is refused whatever it reads, so that is not paid for
            fun fits(found: Box) = found.holdsMost(box) && others.none {
                val o = it.box.inPixels(w, h)
                o.overlaps(found) && o.shareIn(found) <= MOSTLY
            }

            // [region] as [accepted] reads it whole at [found], with the regions that are parts of it; null where that is
            // no reading of the whole
            fun wholeBy(accepted: AcceptedAnswer, found: Box): Pair<PageRegion, List<PageRegion>>? {
                val whole = region.answeredBy(accepted).copy(box = found.onPage(w, h), whole = true)
                val parts = others.filter {
                    it.box.inPixels(w, h).shareIn(found) > MOSTLY && originals(it.original).all { c ->
                        c in originals(whole.original)
                    }
                }
                val kept = (others - parts.toSet()).none { it.box.inPixels(w, h).overlaps(found) } &&
                    characters(whole.original) >= characters(region.original)
                return (whole to parts).takeIf { kept }
            }
            val (whole, parts) = boxedWhole(page, region, 2 * maxOf(box.width, box.height), ::fits) {
                drawnWholePrompt(it, target, region.original)
            }.firstNotNullOfOrNull { (found, answer) ->
                // The wider crop's reading, since the first holds only the part the detector boxed
                val listed = names().ofBox(answer.text("text"))
                val uses = { look: SecondLook -> look.answer?.let { wholeBy(it, found) } != null }
                    .takeUnless { stands(region) }
                val close = ReadingCheck.retranslate(second, page, found, target, to, listed, instructions, uses)
                val accepted = close?.answer
                    ?: AcceptedAnswer.of(answer.text("text").trim(), answer.text("translation").trim(), to)
                accepted?.let { wholeBy(it, found) }?.also { (whole) -> wholeBoxes[whole.box] = found }
            } ?: continue
            read = read.mapNotNull { if (it === region) whole else it.takeUnless { o -> o in parts } }
        }
        return read
    }

    /**
     * [region] once read alone from its own box: null where that read finds no lettering, answered by it where the
     * page read left it unanswered or it [keepsOwn] not (a copy of another region's text), else as the page read answered
     * it, with the page's context. A few characters over the art that come back in a script neither they
     * nor a page in [pageScripts] hold are a mark, as [markChecked] judges one.
     */
    private suspend fun confirmed(
        page: PageImage,
        region: PageRegion,
        margin: Int,
        target: String,
        keepsOwn: Boolean = true,
        pageScripts: Set<Character.UnicodeScript> = emptySet(),
    ): PageRegion? {
        // What the region was read in is written on the page too: a sound effect in kana on a Korean one. Read as Han or
        // as marks alone (轟, ーー), it says nothing of the script its sound is written in
        val own = TargetScripts.originalsOf(region.original)
        val scripts = pageScripts + own
        val mayBeMark = pageScripts.isNotEmpty() && own.any { it != Character.UnicodeScript.HAN } &&
            isShort(region.original) &&
            region.kind != RegionKind.SPEECH && region.kind != RegionKind.CAPTION &&
            region.box.inPixels(page.width, page.height).let { at ->
                Box.smallestHolding(bubbles, (at.left + at.right) / 2, (at.top + at.bottom) / 2) == null
            }
        // A copy, or a region left unanswered, takes only an accepted answer; one that is not leaves the region as it
        // was, unsettled, so Retry asks again rather than replaying it
        val answered = Alone(region).takeIf { keepsOwn && !unanswered(region) }
        val otherwise = Alone(region).takeIf { keepsOwn && stands(region) }
        val alone = askAlone(page, region, margin, target, otherwise = { otherwise }) { reply ->
            when {
                reply == null -> null
                // Long vowel marks read alone keep a region of marks, lettering with no original to answer; a reading
                // with letters the read alone did not find (ハーッ read as ーー) goes as before
                reply.verdict == RegionAnswer.NO_TEXT ->
                    Alone(
                        region.takeIf {
                            MissedText.isLettering(reply.original) && !MissedText.hasOriginal(it.original)
                        },
                    )
                mayBeMark && MissedText.hasOriginal(reply.original) &&
                    !TargetScripts.isWrittenOn(reply.original, scripts) -> Alone(null)
                answered != null -> answered
                unanswered(region) && isMark(region) && isStroke(reply.original) -> Alone(null)
                else -> reply.accepted?.let { Alone(region.answeredBy(it)) }
            }
        } ?: return region
        return alone.region
    }

    /**
     * [region], a few characters over the art, read alone by a question that answers a mark as nothing: null where that
     * read finds no lettering, or an original not written on a page in [scripts] (a squiggle, a stroke of a larger
     * drawn word, kana on a Korean page), its own answer where it shares no character with the page read (嗡嗡 for a misread 嗶), else as the page
     * read answered it, with the page's context.
     */
    private suspend fun markChecked(
        page: PageImage,
        region: PageRegion,
        margin: Int,
        scripts: Set<Character.UnicodeScript>,
        target: String,
    ): PageRegion? {
        // A read that rightly finds nothing is kept, so it is not paid for again
        val marksAsked = missedPrompt(target, region.original, MARKS)
        val otherwise = Alone(region).takeIf { stands(region) }
        val alone = askAlone(page, region, margin, target, marksAsked, { otherwise }) { reply ->
            when {
                reply == null -> null
                !MissedText.isLettering(reply.original) -> Alone(null)
                // ーー or ・・・ is lettering of no script, so no page's scripts can call it foreign: it keeps a block of
                // marks, never a reading with letters it lacks (a squiggle read as ハーッ)
                !MissedText.hasOriginal(reply.original) -> Alone(region.takeIf { !MissedText.hasOriginal(it.original) })
                !TargetScripts.isWrittenOn(reply.original, scripts) -> Alone(null)
                // Han passes on a page whose read wrote none only as a reading of its own: a stroke read as 一 and
                // answered with nothing is a mark, as kana alone would be there
                originals(reply.original).none { it in originals(region.original) } ->
                    reply.accepted?.let { Alone(region.answeredBy(it)) }
                        ?: Alone(null).takeUnless { TargetScripts.originalsOf(reply.original).any { it in scripts } }
                else -> Alone(region)
            }
        } ?: return region
        return alone.region
    }

    /** A numbered block's read: its region, the glyph of its lines, the other blocks' boxes, and whether it is on the art. */
    private class Read(
        val region: PageRegion,
        val glyph: Int,
        val others: List<Box>,
        val onArt: Boolean,
        val refused: Refused?,
        /** The first of its blocks, the only one of a refused join's. */
        val block: Int,
        /** Whether the page read says it holds text, rather than a bubble it passed over. */
        val found: Boolean,
    )

    /** A [region] answered with the text of the regions boxed at [of], where its own box does not hold it. */
    private class Copy(val region: PageRegion, val of: List<PageBox>)

    // Whether [copy] has English no region of [said] has: to the letter anywhere, or as the region it copies reads it
    private fun isUnsaid(copy: Copy, said: List<PageRegion>, w: Int, h: Int): Boolean {
        val text = copy.region.original
        return !unanswered(copy.region) && said.filter { it.lettering.isNotBlank() }.none { o ->
            val at = o.box.inPixels(w, h)
            isCopy(text, o.original) || (
                copy.of.any { it.inPixels(w, h).overlap(at) > FRAGMENT_INSIDE } &&
                    (repeats(text, o.original) || holds(o.original, text))
                )
        }
    }

    /** What a read alone settled a region as: what it became, or null where it goes. */
    private class Alone(val region: PageRegion?)

    // Its blocks hold far less than its original's characters need at [glyph]: part of its text, or none of it
    private fun holdsLittle(region: PageRegion, glyph: Int, w: Int, h: Int): Boolean {
        val chars = MissedText.glyphsOf(region.original)
        return chars >= 2 && region.box.inPixels(w, h).area < SHORT_BOX * chars * glyph * glyph
    }

    // [text] is [of] listed again: long enough to be no sound effect drawn twice, and as like it as difflib's ratio says
    private fun repeats(text: String, of: String) = ReadingVote.normalized(text).size >= REPEAT_LEAST &&
        of.isNotBlank() && ReadingVote.similarity(text, of) >= REPEAT

    // As [repeats], to the letter: what goes with nothing asked, since a near copy can be a line saying the opposite
    // (할 수 있다, 할 수 없다)
    private fun isCopy(text: String, of: String) = !isShort(text) && bare(text) == bare(of)

    /**
     * [text] less [part] of it, or null where it does not hold it to the letter: one line read twice can come back a kana
     * apart, but so can two lines, and text lettered twice costs less than text lost.
     */
    private fun without(text: String, part: String): String? {
        val (all, own) = bare(text) to bare(part)
        return if (own in all) all.replaceFirst(own, "") else null
    }

    private fun holds(text: String, part: String) = without(text, part) != null

    // [text] less what a block read alone says, [read], punctuation aside, as two readings of one line often differ by
    // it. [answer] is what the page read gave that block; any other short reading may only occur in it (え in まえ), which
    // is no evidence it says that line, so it counts only where [short] ones do
    private fun withoutReading(text: String, read: String, answer: String?, short: Boolean): String? {
        val same = answer?.takeIf { isSameAnswer(read, it) }
        val (all, own) = words(text) to words(same ?: read)
        return when {
            own.isEmpty() -> without(text, read)
            same == null && !short && isShort(own) -> null
            else -> if (own in all) all.replaceFirst(own, "") else null
        }
    }

    private fun words(text: String) = bare(text).filter { it.isLetterOrDigit() || it.isSurrogate() || it.isMark() }

    private fun Char.isMark() =
        category == CharCategory.NON_SPACING_MARK || category == CharCategory.COMBINING_SPACING_MARK

    /** Whether [own], what a block read alone says, is the [page] read's answer for that block: a character apart at most. */
    private fun isSameAnswer(own: String, page: String): Boolean {
        val (a, b) = ReadingVote.normalized(own) to ReadingVote.normalized(page)
        val apart = ReadingVote.opcodes(a, b).filter { it.tag != ReadingVote.Tag.EQUAL }
            .sumOf { maxOf(it.aEnd - it.aStart, it.bEnd - it.bStart) }
        return words(own) == words(page) || repeats(own, page) || (minOf(a.size, b.size) >= 2 && apart <= 1)
    }

    // [others] say all of [text]: one repeats it, or between them they leave nothing of it
    private fun isSaid(text: String, others: List<String>) = others.any { repeats(text, it) } ||
        !MissedText.isLettering(others.fold(text) { left, part -> without(left, part) ?: left })

    // One character at most: a stroke, or a mark, that a read alone hands back as text
    private fun isStroke(text: String) = ReadingVote.normalized(text).size <= 1

    // A stroke the page read took for no line: speech or a caption of one character (え, 네, 嗯) is text
    private fun isMark(region: PageRegion) =
        isStroke(region.original) && region.kind != RegionKind.SPEECH && region.kind != RegionKind.CAPTION

    // [text] holds all of [part], long enough to be no sound effect drawn twice
    private fun holdsAll(text: String, part: String) = ReadingVote.normalized(part).size.let {
        it >= REPEAT_LEAST && ReadingVote.longestRun(text, part) == it
    }

    // [text] and [of] share a run as long as a repeat must be
    private fun sharesRun(text: String, of: String) = ReadingVote.longestRun(text, of) >= REPEAT_LEAST

    // Too short to be told from a sound effect drawn twice
    private fun isShort(text: String) = ReadingVote.normalized(text).size < REPEAT_LEAST

    // One kana or Hangul character read alone in a script the page's read wrote none of is a mark, as [markChecked]
    // judges one (カ on a Chinese page's gutter); longer, it may be a sound effect left in its own script. A page read
    // into no original text has none to judge by
    private fun isForeignMark(text: String, scripts: Set<Character.UnicodeScript>) = scripts.isNotEmpty() &&
        ReadingVote.normalized(text).size == 1 && !TargetScripts.isWrittenOn(text, scripts)

    private fun numberedAnswer(text: String): JsonObject? =
        AiContract.answerObjectOrNull(text)?.takeIf { it["boxes"] is JsonArray }

    /**
     * The blocks read as one region each, in the order of their first: each answered as text, joined to those it
     * lists in "with" (from 1). A listed block answered none or left out joins too (a bubble's other columns) within
     * [reach] only, so a speck does not stretch a region across the art; past it, one left out is a blank region of its
     * own, read alone later (its text given to the block listing it), as is a detected bubble no block was read in. A
     * join apart by [splitsBubbles], or whose box takes in another block given a region, is refused: each of its blocks
     * is then read alone, the join's answer kept for where that settles nothing.
     */
    private fun joined(
        blocks: List<TextBlock>,
        answers: Map<Int, JsonObject>,
        reach: Int,
        splitsBubbles: Boolean,
    ): List<Join> {
        val texted = answers.filterValues { it.text("kind") != NO_TEXT }.keys
        val root = IntArray(blocks.size) { it }
        fun find(i: Int): Int = if (root[i] == i) i else find(root[i]).also { root[i] = it }
        for (i in texted) {
            for (j in answers.getValue(i).numbers("with").map { it - 1 }) {
                if (j == i || j !in blocks.indices) continue
                if (j in texted || gap(blocks[i].box, blocks[j].box) <= reach) root[find(j)] = find(i)
            }
        }
        val listed = texted.flatMap { i -> answers.getValue(i).numbers("with").map { it - 1 } }
            .filterTo(HashSet()) { it in blocks.indices && it !in answers }
        // A detected bubble no block was read in holds text the answer missed (the detector gives a bubble one block)
        val readIn = texted.mapNotNullTo(HashSet()) { blocks[it].bubble }
        val unread = blocks.indices.filter { it !in texted && blocks[it].bubble.let { b -> b != null && b !in readIn } }
        val lettered = texted + listed + unread
        return blocks.indices.groupBy(::find).values.filter { group -> group.any { it in lettered } }.flatMap { group ->
            val around = Box.around(group.map { blocks[it].box })
            // Two bubbles, detected or balloons the detector missed, are two speakers; so are a balloon's text and text
            // on other paper, as its walls bound its speech, and two papers walled apart (two loose balloons). Sky a speed
            // line cuts may still be one
            val bubbles = group.mapNotNull { blocks[it].bubble ?: blocks[it].balloon }.distinct()
            val papers = group.mapNotNull { blocks[it].paper?.box }.distinct()
            val walled = group.any { a -> group.any { blocks[it].box in blocks[a].apartFrom } }
            val apart = bubbles.size > 1 || (papers.size > 1 && (walled || group.any { blocks[it].balloon != null }))
            if (group.size > 1 &&
                ((splitsBubbles && apart) || lettered.any { it !in group && blocks[it].box.overlaps(around) })
            ) {
                // Every block, as the model answers a joined bubble's other columns as no text
                val refused = Refused(group, splitsBubbles && apart)
                group.map { Join(listOf(it), refused) }
            } else {
                listOf(Join(group))
            }
        }.sortedBy { it.blocks.first() }
    }

    /** Blocks read as one region; [refused] is the join a block read alone was taken out of. */
    private class Join(val blocks: List<Int>, val refused: Refused? = null)

    /** A refused join's [blocks], [apart] where they are two speakers' rather than one text round another's. */
    private class Refused(val blocks: List<Int>, val apart: Boolean)

    /**
     * What a region came to once [asked] about alone, null where it goes; [settled] where a read alone
     * said so, [unread] as it is left unanswered where none did and it holds text.
     */
    private class Piece(
        val asked: PageRegion,
        val region: PageRegion?,
        val blank: Boolean,
        val refused: Refused?,
        val block: Int?,
        val settled: Boolean,
        val unread: PageRegion?,
        /** The text its own read wrote without English, empty where it wrote none. */
        val heard: String,
        /** Whether the join's own answer says nothing of it ([leftOut]). */
        val isApart: Boolean = false,
    ) {
        fun apart() = Piece(asked, region, blank, refused, block, settled, unread, heard, isApart = true)

        /** [apart], lettered as [own], the page read's answer for it. */
        fun apart(own: PageRegion) =
            Piece(asked, own, blank = false, refused, block, settled = true, unread = null, heard, isApart = true)
    }

    // The short text the page read answered [piece]'s block with, where [whole], its join's answer, is another block's
    // alone: a few characters occurring in that line (え in まえ) are no evidence it says them too
    private fun leftOut(piece: Piece, whole: PageRegion, translated: Map<Int, String>): String? =
        translated[piece.block]?.takeIf { own ->
            own.isNotBlank() && isShort(own) && own.trim() != whole.original &&
                piece.refused!!.blocks.any { translated[it]?.trim() == whole.original }
        }

    /** A refused join's own answer, lettered as [region] in the place of [at], for the blocks it [covers]. */
    private class JoinedAnswer(val region: PageRegion?, val at: Piece, val covers: List<Piece>)

    /**
     * [whole], a refused join's own answer, where one of its blocks has none, or one of its own the join says nothing of
     * ([Piece.isApart]); null where each has. It takes the place of a block's read only where its original holds that
     * read's and more, so no text goes unlettered: read otherwise, both are, as a sentence twice costs less than one
     * lost. The block the page read gave its text to ([translated], to that text) reads near enough the same where it
     * reads the same line.
     */
    private fun joinedAnswer(
        refused: Refused,
        whole: PageRegion,
        pieces: List<Piece>,
        translated: Map<Int, String>,
        page: Box,
        written: Boolean,
    ): JoinedAnswer? {
        val (own, others) = pieces.partition { it.refused === refused }
        val open = own.filter { it.region == null }
        if (open.isEmpty() && own.none { it.isApart }) return null
        fun left(text: String, p: Piece, read: String, short: Boolean = false) =
            withoutReading(text, read, translated[p.block], short)
        // Text a block read as its own and the join's lacks is still unanswered
        val answered = open.filter { p ->
            !p.isApart && (p.unread?.original.isNullOrEmpty() || left(whole.original, p, p.unread.original) != null)
        }
        // Lettered already as another region's
        if (others.any { o ->
                o.region?.let { it.lettering.isNotBlank() && isCopy(whole.original, it.original) } == true
            }
        ) {
            return open.firstOrNull()?.let { JoinedAnswer(null, it, answered) }
        }
        // Every block with an answer of its own, the one the page read gave this line to says part of it, however short
        fun isItsLine(p: Piece) = open.isEmpty() && translated[p.block]?.trim() == whole.original
        fun held(short: Boolean) = own.filter { it.region != null && !it.isApart }
            .fold(emptyList<Piece>() to whole.original) { (held, text), p ->
                left(text, p, p.region!!.original, short || isItsLine(p))
                    ?.takeIf { bare(p.region.original).isNotEmpty() }
                    ?.let { held + p to it } ?: (held to text)
            }
        // Reads that between them say all of it leave it nothing of its own to add, the short ones too
        held(short = true).let { (all, rest) -> if (all.isNotEmpty() && !MissedText.isLettering(rest)) return null }
        val held = held(short = false).first
        val covers = answered + held
        // Boxed round all its blocks only where that crosses no other text, a block no read could make out included
        val around = whole.box.inPixels(page.width, page.height)
        val crosses = refused.apart || pieces.any { o ->
            val beside = o.region ?: o.asked.takeIf { o.refused != null || (written && !o.settled) }
            o !in covers && beside != null && beside.box.inPixels(page.width, page.height).overlaps(around)
        }
        // Else on the block that answered for them, where that one has no other answer; every block with one of its own,
        // the line it was given to was read alone as another
        val at = covers.firstOrNull { it.block in translated } ?: covers.firstOrNull() ?: open.firstOrNull()
            ?: return null
        return JoinedAnswer(whole.copy(box = if (crosses) at.asked.box else whole.box), at, covers)
    }

    // The one kind [answers] agree on, past any answered as no text or a word the question never offered; null where
    // two differ
    private fun kindOf(answers: List<JsonObject>) =
        answers.mapNotNull { a -> RegionKind.entries.firstOrNull { it.name.lowercase() == a.text("kind") } }
            .distinct()
            .singleOrNull()

    // A sound effect the read translated without writing it out (ゴシゴシ as "Splash!"): English for detected text, not a
    // mark's junk, which comes back with no English or no kind
    private fun soundUntranscribed(region: PageRegion) =
        region.kind == RegionKind.SFX && region.original.isBlank() && region.lettering.isNotBlank()

    private fun soundUntranscribed(answer: JsonObject) = answer.text("kind") == RegionKind.SFX.name.lowercase() &&
        answer.text("text").isBlank() && answer.text("translation").isNotBlank()

    // Whether this holds [box], give or take the few pixels a model boxes short
    private fun Box.holdsMost(box: Box) = left <= box.left + HOLD && top <= box.top + HOLD &&
        right >= box.right - HOLD && bottom >= box.bottom - HOLD

    private fun gap(a: Box, b: Box) = maxOf(a.gapX(b), a.gapY(b), 0)

    /**
     * Whether text answered as a sign is drawn into the scene: [DRAWN_CHARACTERS] or more of them, in [lines] at least
     * [DRAWN_GLYPH] times the page's speech glyph. Shorter or smaller ones are sound effects and stray strokes far more
     * often than signs, so they go as any other region.
     */
    private fun isDrawn(original: String, lines: List<Box>, speechGlyph: Int) =
        characters(original) >= DRAWN_CHARACTERS && lines.isNotEmpty() &&
            TextBlocks.glyphOf(lines) >= DRAWN_GLYPH * speechGlyph

    private fun characters(text: String) = text.codePoints().filter(Character::isLetterOrDigit).count()

    /**
     * [regions] of an overlaid page with the notes beside them read apart: a model reading the page whole folds a
     * note written next to a bubble into that bubble's English, so the note keeps its original and is lettered in
     * the bubble too. Each block of the detector's no region's lettering covers is read with its nearest region,
     * both boxed; one with original characters and English becomes its own region, and the region keeps its own.
     */
    private suspend fun withSideNotes(page: PageImage, regions: List<PageRegion>): List<PageRegion> {
        val w = page.width
        val h = page.height
        val found = MissedText.findBeside(textLines(), regions, w, h)
        val read = regions.toMutableList()
        val added = mutableListOf<PageRegion>()
        val beside = mutableListOf<Pair<Int, PageRegion>>()
        val margin = 2 * found.glyph
        for (block in found.blocks) {
            // Only text a region may have swallowed: one far from every region was never read into one
            val near = MissedText.nearest(block, read, w, h) ?: continue
            val boxes = listOf(block, read[near].box.inPixels(w, h))
            val at = Box.around(boxes).grown(margin, within = page.bounds)
            val crop = page.part(at.left, at.top, at.right, at.bottom, CROP_SIDE, outlines = boxes)
            val isShown = read[near].lettering.isNotBlank() && stands(read[near])
            val (english, own) = second.refined(crop.jpeg, SIDE_NOTE_PROMPT, isShown, ::noteIn) ?: continue
            if (own.isNotBlank()) read[near] = read[near].copy(lettering = own)
            val note =
                PageRegion(block.onPage(w, h), original = "", lettering = english, letterBox = block.onPage(w, h))
            if (own.isBlank() && isSameLine(read[near], note)) beside += near to note else added += note
        }
        // Once every block is read, so each is asked about beside the boxes the page read gave
        for ((near, note) in beside) {
            val others = read.filterIndexed { i, _ -> i != near } + added
            val joined = joinedBeside(read[near], note, others, found.glyph, page)
            if (joined != null) read[near] = joined else added += note
        }
        return read + added
    }

    // A side note's English and that of the region beside it, blank for none. The one judge of such a reply: one giving
    // either box English in another script is refused whole, so it is not lettered, and English with no original under it
    // is already clean, so an English-only bubble beside a region stays
    private fun noteIn(reply: String): Pair<String, String>? {
        val answer = AiContract.answerObjectOrNull(reply) ?: return null
        val red = answer["red"] as? JsonObject ?: return null
        val english = red.text("english")
        val own = (answer["blue"] as? JsonObject)?.text("english").orEmpty()
        return (english to own).takeIf {
            red.flag("original") && english.isNotBlank() &&
                listOf(english, own).none { TargetScripts.foreignTo(it, to) }
        }
    }

    private fun isSameLine(region: PageRegion, note: PageRegion) = words(region.lettering).let {
        it.isNotEmpty() && it.equals(words(note.lettering), ignoreCase = true)
    }

    /**
     * [region] over [note]'s place too, its own box holding none of the English both have: one line boxed beside its
     * place. Null where they are more than a [glyph] apart, which two balloons saying the same are, or where other text
     * lies between, which would be erased with them; lettered twice is the lesser harm.
     */
    private fun joinedBeside(
        region: PageRegion,
        note: PageRegion,
        others: List<PageRegion>,
        glyph: Int,
        page: PageImage,
    ): PageRegion? {
        fun boxesOf(r: PageRegion) = listOfNotNull(r.box, r.letterBox).map { it.inPixels(page.width, page.height) }
        val at = note.box.inPixels(page.width, page.height)
        val own = boxesOf(region) + at
        val all = Box.around(own)

        // A detected line can run from the region into the note, so it is theirs by what the boxes hold of it together
        fun isTheirs(line: Box) = (line.top until line.bottom).sumOf { y ->
            (line.left until line.right).count { x -> own.any { it.holds(x, y) } }
        } > FRAGMENT_INSIDE * line.area
        val between = others.flatMap(::boxesOf) + textLines().filterNot(::isTheirs)
        if (!isSameLine(region, note) || gap(own.first(), at) > glyph || between.any(all::overlaps)) return null
        val letters = Box.around(listOf((region.letterBox ?: region.box).inPixels(page.width, page.height), at))
        return region.copy(
            box = Box.around(listOf(own.first(), at)).onPage(page.width, page.height),
            letterBox = letters.onPage(page.width, page.height),
        )
    }

    /**
     * What a region [reread] alone came to: [region], null where it goes, once [settled]; else left as the page read
     * gave it, with the text it was [heard] as where the reply held some. [madeOut] where the reply could be read and
     * says what the region is.
     */
    private class Reread(
        val region: PageRegion?,
        val settled: Boolean = true,
        val madeOut: Boolean = true,
        val heard: String? = null,
    )

    /**
     * [region] read again alone in a crop [margin] wider. Only an accepted answer is taken; a region with no original may
     * also rightly read as nothing, and one with its own is left as drawn ([PageRegion.foundEmpty]). Text left
     * untranslated is asked again on Retry, as is a garbled reply, unless the region is lettered already or is [noise],
     * which nothing but text of its own makes any. A stroke handed back is no text either, for a region of noise or a blank one ([markChecked]).
     */
    private suspend fun reread(
        page: PageImage,
        region: PageRegion,
        margin: Int,
        target: String,
        noise: Boolean,
    ): Reread {
        var heard: String? = null
        fun unsettled() = Reread(region, settled = false, madeOut = false, heard)
        val isShown = region.lettering.isNotBlank() && stands(region)
        return askAlone(page, region, margin, target, otherwise = { unsettled().takeIf { isShown } }) { reply ->
            when {
                reply == null -> Reread(null, madeOut = false).takeIf { noise }
                reply.accepted != null -> Reread(region.answeredBy(reply.accepted))
                reply.verdict == RegionAnswer.NO_TEXT && !MissedText.hasOriginal(region.original) -> Reread(region)
                // An answer though it leaves the region unanswered: kept, or every Retry would pay for the same one
                reply.isBlank -> Reread(
                    // English that only holds some original letters still was paid for, so it stays lettered
                    if (MissedText.isLeftOut(region, to)) region.copy(lettering = "", foundEmpty = true) else region,
                )
                isStroke(reply.original) && (noise || region.original.isBlank()) ->
                    Reread(region.takeIf { it.lettering.isNotBlank() }, heard = reply.original)
                else -> null.also { heard = reply.original }
            }
        } ?: unsettled()
    }

    /** [region] as a [reread] of it kept before answered it in words, null where none did: nothing is asked. */
    private suspend fun keptWords(page: PageImage, region: PageRegion, margin: Int, target: String): PageRegion? =
        second.keptAboutImage(cropOf(page, region, margin).jpeg, missedPrompt(target, region.original)) { reply ->
            RegionReply.of(reply, to)?.accepted?.takeIf { it.translation.any(Char::isLetter) }?.let(region::answeredBy)
        }

    /**
     * [region] asked about alone, boxed in a crop [margin] wider, its reply read as every region's is ([RegionReply]);
     * null where [settles] makes nothing of it, and only a reply it settles on is kept for a later run. A garbled one
     * is read as null. [otherwise] is what any reply but a blank settles as where the region is lettered already, so
     * Retry does not pay for it again.
     */
    private suspend fun <T : Any> askAlone(
        page: PageImage,
        region: PageRegion,
        margin: Int,
        target: String,
        prompt: String? = null,
        otherwise: () -> T? = { null },
        settles: (RegionReply?) -> T?,
    ): T? {
        val question = prompt ?: missedPrompt(target, region.original)
        return second.readAboutImage(cropOf(page, region, margin).jpeg, question) { reply ->
            settles(RegionReply.of(reply, to)) ?: if (reply.isNotBlank()) otherwise() else null
        }
    }

    private fun cropOf(page: PageImage, region: PageRegion, margin: Int): EncodedImage {
        val box = region.box.inPixels(page.width, page.height)
        val (left, top, right, bottom) = box.grown(margin, within = page.bounds)
        return page.part(left, top, right, bottom, CROP_SIDE, outlines = listOf(box))
    }

    private suspend fun closeUp(page: PageImage, region: PageRegion): PageRegion {
        val w = page.width
        val h = page.height
        val x0 = region.box.left * w
        val y0 = region.box.top * h
        val x1 = region.box.right * w
        val y1 = region.box.bottom * h
        // generous sideways: a scanlator's English often runs well past the original column
        val px = 0.6f * (x1 - x0) + 20
        val py = 0.25f * (y1 - y0) + 20
        val cx0 = max(0f, x0 - px).toInt()
        val cy0 = max(0f, y0 - py).toInt()
        val cx1 = min(w.toFloat(), x1 + px).toInt()
        val cy1 = min(h.toFloat(), y1 + py).toInt()
        if (cx1 <= cx0 || cy1 <= cy0) return region
        val crop = page.part(cx0, cy0, cx1, cy1, CROP_SIDE)
        // an unreadable answer costs only the lettering's own box, since the first read's box still serves
        val inCrop =
            second.refined(crop.jpeg, closeUpPrompt(crop), stands = true) {
                AiContract.answerObjectOrNull(it)?.boxIn(crop)
            } ?: return region
        val cw = (cx1 - cx0).toFloat()
        val ch = (cy1 - cy0).toFloat()
        return region.copy(
            letterBox = PageBox(
                (cx0 + inCrop.left * cw) / w,
                (cy0 + inCrop.top * ch) / h,
                (cx0 + inCrop.right * cw) / w,
                (cy0 + inCrop.bottom * ch) / h,
            ),
        )
    }

    private fun JsonObject.region(image: EncodedImage): PageRegion? {
        val box = boxIn(image) ?: return null
        return PageRegion(box, text("text"), text("english"), letterBox = null)
    }

    /** The answer's box as fractions of [image], read in the convention the engine's model was asked for. */
    private fun JsonObject.boxIn(image: EncodedImage): PageBox? {
        val v = ((this["box_2d"] ?: this["box"]) as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull?.toFloat() }
            ?.takeIf { it.size == 4 } ?: return null
        val box = when (engine.boxes) {
            BoxStyle.PIXELS -> PageBox(v[0] / image.width, v[1] / image.height, v[2] / image.width, v[3] / image.height)
            BoxStyle.YX_1000 -> PageBox(v[1] / 1000, v[0] / 1000, v[3] / 1000, v[2] / 1000)
            BoxStyle.XY_1000 -> PageBox(v[0] / 1000, v[1] / 1000, v[2] / 1000, v[3] / 1000)
        }
        val clamped = PageBox(
            box.left.coerceIn(0f, 1f),
            box.top.coerceIn(0f, 1f),
            box.right.coerceIn(0f, 1f),
            box.bottom.coerceIn(0f, 1f),
        )
        return clamped.takeIf { it.right > it.left && it.bottom > it.top }
    }

    private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull == true

    private fun JsonObject.text(key: String) = this[key]?.stringOrNull().orEmpty()

    private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.numbers(key: String) =
        (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull }

    private fun boxShape(image: EncodedImage) = when (engine.boxes) {
        BoxStyle.PIXELS -> "\"box\": [x0, y0, x1, y1]" to "box in pixels of this ${image.width}x${image.height} image"
        BoxStyle.YX_1000 ->
            "\"box_2d\": [ymin, xmin, ymax, xmax]" to "box_2d in 0-1000 coordinates of the image, y first"
        BoxStyle.XY_1000 -> "\"box\": [x0, y0, x1, y1]" to "box in 0-1000 coordinates of the image width and height"
    }

    // By block, not by place: asked for every place characters show, Qwen3-VL gave a region per word
    private fun wholePrompt(image: EncodedImage): String {
        val (shape, unit) = boxShape(image)
        return "On this manga page English lettering was drawn over the original Japanese text, which was never " +
            "erased, so in places both overlap. List each separate block of lettering where Japanese, Chinese or " +
            "Korean characters are still visible, including ones touching the English: a speech bubble, each part " +
            "of two bubbles joined together, a caption, a sign, or a note written outside a bubble, which is its " +
            "own block and never part of the bubble's. For each give one box covering the original and the English " +
            "lettered on it, and all of that block's English, word for word. Do not read or transcribe the " +
            "original. Reply with only JSON: {\"regions\": [{$shape, \"text\": original text, \"english\": the " +
            "English lettered there}]}, $unit."
    }

    // The labels are named as labels, since a model read a lone number on the page as its text
    private fun numberedPrompt(target: String, image: EncodedImage, listed: PageNames, learns: Boolean): String {
        val (shape, unit) = boxShape(image)
        return "This manga page has numbered red boxes around text found on it. The red numbers are labels added " +
            "for you, not text on the page. For each numbered box, read the text inside that box and translate it " +
            "into $target, as dialogue in the context of the whole page, keeping every name and form of address. " +
            "A box may hold a speech bubble, a " +
            "caption, a sound effect, a sign in the scene, or no text at all (part of the drawing): then give " +
            "empty strings and kind \"$NO_TEXT\". When several boxes hold the parts of one speech bubble or one " +
            "sentence, answer them as one: give the first box the whole text and its whole translation, and list " +
            "the other boxes' numbers in its \"with\". Then list any text on the page that is outside every box, " +
            "such as a sound effect drawn into the art. ${soundEffects(
                target,
            )}$guide Reply with only JSON: {\"boxes\": " +
            "[{\"n\": 1, \"with\": [], \"kind\": \"speech\" | \"caption\" | \"sfx\" | \"$SIGN\" | " +
            "\"$NO_TEXT\", \"text\": original text, \"translation\": its translation into $target}], " +
            "\"outside\": [{$shape, \"kind\": \"speech\" | \"caption\" | \"sfx\" | \"$SIGN\", " +
            "\"text\": original text, \"translation\": its translation}]}, each outside " +
            "$unit." + AiContract.spellings(listed.ofPage) + (if (learns) AiContract.NAMES else "")
    }

    // The text is named, so the box is drawn round that text and not round its neighbours
    private fun wholeTextPrompt(image: EncodedImage, original: String): String {
        val (shape, unit) = boxShape(image)
        return "This crop from a manga page shows the text \"$original\"; only part of it is inside the red box. " +
            "Give one box around all of that text, every character of it, and nothing else. Reply with only JSON: " +
            "{$shape} with $unit."
    }

    // Not given the first read's text: that read saw only the part in the box, and naming it keeps the model to it
    private suspend fun drawnWholePrompt(image: EncodedImage, target: String, first: String): String {
        val (shape, unit) = boxShape(image)
        return "This crop from a manga page shows lettering drawn into the art, such as a sign, a title or the name " +
            "of a technique; only part of it may be inside the red box. Give one box around all of that lettering, " +
            "every character of it and nothing else, read all of it, and translate it into $target, keeping every " +
            "name.$guide Reply with only JSON: {$shape, \"text\": original text, \"translation\": its translation} " +
            "with $unit." + AiContract.spellings(names().ofBox(first))
    }

    // Asked to transcribe too, since naming the words keeps the box on the right lettering
    private fun closeUpPrompt(image: EncodedImage): String {
        val (shape, unit) = boxShape(image)
        return "This crop from a manga page has English lettering drawn over or beside the original text. " +
            "Transcribe the English that belongs with the text near the centre of the crop, word for word, " +
            "choosing the reading that fits the sentence where a word is unclear. Also give one box around " +
            "all of that lettering, the original and the English together, including any outline around the " +
            "letters. Reply with only JSON: {\"english\": \"...\", $shape} with $unit."
    }

    // [first] is what the page read answered the box as, which decides the names listed ([PageNames.ofBox])
    private suspend fun missedPrompt(target: String, first: String, nothing: String = "no such text") =
        "Read the Japanese, Chinese or Korean text inside the red box of this manga crop and translate it into " +
            "$target, keeping every name and form of address. If it holds $nothing, give empty strings. " +
            "${soundEffects(target)}$guide Reply with only JSON: {\"text\": \"...\", \"translation\": \"...\"}." +
            AiContract.spellings(names().ofBox(first))

    companion object {
        // Claude scales a larger image down to these, so the pixels it answers in are the ones sent
        private const val WHOLE_SIDE = 1568
        private const val WHOLE_PIXELS = 1_150_000
        private const val CROP_SIDE = 1000

        // A numbered page is read at about its full size: shrunk to the size above, a model misread one character
        // for another of like shape (貴女 for 貢女), and a misread name or word carries into the translation
        private const val NUMBERED_SIDE = 2100
        private const val NUMBERED_PIXELS = 3_000_000
        private const val NO_TEXT = "none"

        // A text this like another's (difflib's ratio) is that one listed again
        private const val REPEAT = 0.8
        private const val REPEAT_LEAST = 4

        // A read alone of a few characters over the art: measured on squiggles and a sound effect's strokes, which it
        // answers as punctuation or nothing, against sound effects it reads whole
        private const val MARKS =
            "no such text, or only a mark, a squiggle, or strokes that are part of a larger drawn word"

        // A box read round a whole text may sit this many pixels inside the part found and still hold it, or of the
        // crop's edge and still run to it
        private const val HOLD = 4

        // A region this much inside a drawing read whole is part of it read apart
        private const val MOSTLY = 0.5

        // A region's box under this share of its characters' squares at its glyph holds only part of its text
        private const val SHORT_BOX = 0.5

        // A block lying more than this share inside another region's box is a stroke of that region's lettering
        private const val FRAGMENT_INSIDE = 0.5

        // How many texts outside every block a page's read has checked alone, a request or more each: twice the most in
        // an original script that any of 2,027 captured page reads listed (all but two listed two or fewer)
        private const val MAX_OUTSIDE = 8

        // How much wider the crop is asked again where the text runs past the first one
        private const val WIDER = 3
        private const val SIGN = "sign"
        private const val CAPTION = "caption"

        private val regionList = AiContract.BareList("regions") { it is JsonObject }

        /**
         * How a sound effect or an exclamation is translated into [target], by its English name. English keeps the
         * wording it always had, so its questions' keys and kept answers stay as they are. Asked for a translation
         * alone, models explain a sound effect in brackets ("Roar (sound of airplane)"); asked for "the sound itself",
         * one spelled the Japanese in Latin letters ("Kuse-shi!" for an insult).
         */
        internal fun soundEffects(target: String): String =
            "Translate a sound effect or an exclamation into " +
                (if (target.startsWith("English")) "an English one" else "one in $target") +
                ", never Japanese spelled in Latin letters, and give one translation, with no alternatives and no " +
                "explanation in brackets."

        // Measured on 64 crops from four sources: every sign was 3 characters or more, every false answer 2 or fewer
        private const val DRAWN_CHARACTERS = 3
        private const val DRAWN_GLYPH = 1.4

        // Measured on the test pages' phone run: small print's box holds 0.26 to 0.40 of its characters' square at the
        // page's glyph, a sign or caption that fits its box 1.0 and up
        private const val SMALL_AREA = 0.6

        // A block mostly inside a region's box is its own
        private const val SMALL_INSIDE = 0.5

        private const val SIDE_NOTE_PROMPT = "This crop from a manga page has English lettering drawn over the " +
            "original text, which was never erased. It has a red box and a blue box. For each box give the English " +
            "lettered inside that box only, word for word, or an empty string if there is none, and whether any " +
            "Japanese, Chinese or Korean characters are visible inside the red box. Reply with only JSON: " +
            "{\"red\": {\"english\": \"...\", \"original\": true or false}, \"blue\": {\"english\": \"...\"}}."
    }
}

/**
 * An answer's regions, more than a page holds reading as garbled: each region lettered is asked about again on its own,
 * so a runaway list would be a request apiece. An answer of other fields and no list is garbled too: the pieces of a
 * bare list cut off part way, which is no page without text.
 */
private fun regionsIn(answer: JsonObject): List<JsonElement>? =
    (answer["regions"] as? JsonArray).orEmpty()
        .takeIf { it.size <= MAX_REGIONS && ("regions" in answer || answer.isEmpty()) }

private const val MAX_REGIONS = 100
