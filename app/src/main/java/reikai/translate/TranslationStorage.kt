package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.local.ChapterAddress
import reikai.domain.local.MovedChapter
import reikai.domain.local.PendingCarries
import reikai.domain.local.PendingCarry
import reikai.domain.local.keptBy
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.RenewedChapter
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult
import reikai.translate.page.PageMarks
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Every stored translation, the cache and the storage folder, which every writer reaches through a [Session] taken as
 * its work starts. Answers are keyed by what was sent, so nothing a key holds can make them miss. Translate again
 * marks a chapter ([renew]), whose runs then count only what it was answered since; Delete translation deletes its
 * answers ([forget]); Clear translations deletes everything and starts a new generation, so a session taken before
 * the clear ended has every later write dropped.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationStorage(
    private val cache: TranslationCacheRepository,
    private val files: TranslationFiles,
    private val pending: PendingCarries,
    /** What was deleted or translated whole and when, by which a reader's earlier taps end. */
    val taps: TranslationTaps = TranslationTaps(),
    private val clock: AnswerClock = AnswerClock(),
) {

    @Volatile private var generation = 0

    // Every write and every read of what a forget deletes, so a forget is never seen half done
    private val writing = Mutex()

    // One per generation, so the writes a job makes in one keep together
    @Volatile private var current = Session(0)

    // The decision each chapter's pages in a language were last planned under, with the stamp of that plan
    private val plannedPages = ConcurrentHashMap<Pair<ChapterKey, String>, Pair<Long, String>>()
    private val planStamps = AtomicLong()

    // The stamp of each chapter's last forget or Translate again, by its ChapterKey, and of each local move away from an
    // address, by its owner and chapter address
    private val forgotten = ConcurrentHashMap<Any, Long>()

    // When each answer of no use this process kept was, by [Tap.tick], for a tap made since to end; one kept before the
    // app started is older than any
    private val spentAt = ConcurrentHashMap<String, Long>()

    // What a chapter's units file refused, by chapter and language: it goes in with the next write there, as the cache
    // may let it go, and the chapter is not finished until it does
    private val owed = ConcurrentHashMap<Pair<ChapterKey, String>, Map<String, String>>()

    // The names the folder refused, or whose chapter's address is another's until a carry, by the same rule
    private val owedNames = ConcurrentHashMap<Pair<ChapterKey, String>, Set<NameAnswer>>()

    fun session() = current

    /**
     * A stamp for a plan about to read what it keys by, later than every one handed out before; taken under the lock a
     * delete holds, so a plan never reads what a delete under way is still removing.
     */
    suspend fun planStamp() = writing.withLock { planStamps.incrementAndGet() }

    /**
     * Records [decision] as what [chapter]'s pages in [to] are planned under, before any run under it writes, unless a
     * plan begun after [stamp] recorded first, so a run planned earlier keeps nothing rather than replace a later page.
     */
    fun planPages(chapter: TranslatedChapter, to: String, decision: String, stamp: Long) {
        plannedPages.merge(chapter.key to to, stamp to decision) { held, new -> maxOf(held, new, BY_STAMP) }
    }

    // By its chapter key, or the address a local move carried it away from
    private fun forgottenAt(chapter: TranslatedChapter) =
        maxOf(endedAt(chapter), forgotten[chapter.owner to chapter.chapterUrl] ?: 0)

    // By what ended its answers rather than moved them: a delete or Translate again
    private fun endedAt(chapter: TranslatedChapter) = forgotten[chapter.key] ?: 0

    /**
     * Whether Translate again, Delete translation or a local move reached [chapter] after the plan that took [stamp],
     * so nothing it is answered is kept: a run of it stops, pays for nothing more, and is planned anew.
     */
    fun isEnded(chapter: TranslatedChapter, stamp: Long) = (stamp <= forgottenAt(chapter)).also { ended ->
        if (ended) renewing.computeIfPresent(chapter.key) { _, _ -> true }
    }

    // The chapters whose Translate again mark is being written, each with whether a run was told meanwhile that it is over
    private val renewing = ConcurrentHashMap<ChapterKey, Boolean>()

    // Stamped before the work it ends is stopped or deleted, so a run that begins meanwhile already asks for nothing; a
    // plan waits for the lock to take its own, later stamp, so it reads what the work left
    private fun end(keys: List<Any>) {
        val stamp = planStamps.incrementAndGet()
        keys.forEach { forgotten[it] = stamp }
    }

    /** Deletes every stored translation; false when some of the storage folder's could not be deleted. */
    suspend fun clear(): Boolean = writing.withLock {
        taps.allOver()
        cache.clear()
        val whole = files.clearAll()
        owed.clear()
        owedNames.clear()
        // Nothing is left to carry, and an address they leave would take nothing until they were
        if (whole) pending.drop(pending.all())
        generation += 1
        current = Session(generation)
        whole
    }

    /**
     * Translate again for [chapters] into [to]: every run planned before keeps nothing more, and [stop] is told under the
     * same lock. Nothing is deleted, not even a finished mark: the database marks each chapter in [to], one transaction
     * however many, and until it finishes whole into [to] or is deleted its runs count only what it was answered since
     * (by id, [renewal]) and answers any chapter paid for since, so it asks anew for every line and page, while what it
     * held before stays shown ([previous]) until each new answer replaces it. Where the mark cannot be written (a full
     * phone) it throws and the runs go on, but for the chapters handed to [cutShort], told meanwhile they were over.
     */
    suspend fun renew(
        chapters: List<TranslatedChapter>,
        to: String,
        cutShort: (Set<ChapterKey>) -> Unit = {},
        stop: () -> Unit,
    ) = writing.withLock {
        val keys = chapters.map { it.key }
        val before = keys.associateWith { forgotten[it] }
        keys.forEach { renewing[it] = false }
        // Ended before the mark is written, or a run would find nothing kept under it and pay for all of it again
        end(keys)
        val renewed = runCatching {
            // Their names' times are in files the mark must be later than too
            chapters.groupBy { it.owner }.values.forEach { val _ = namesIn(it, to) }
            cache.renew(chapters.map { it.renewedIn(to) }, clock.after(cache.newestPaid()))
        }
        if (renewed.isFailure) {
            before.forEach { (key, at) -> if (at == null) forgotten -= key else forgotten[key] = at }
        }
        val told = keys.filterTo(HashSet()) { renewing.remove(it) == true }
        renewed.onFailure { e ->
            cutShort(told)
            throw e
        }
        val _ = written { cache.forgetRows(chapters.map { it.cached }, SpentAnswers.ROWS) }
        stop()
    }

    /**
     * Ends [chapters]' stored translations for Delete translation: every run planned before keeps
     * nothing more, [stop] is told under the same lock, then the cache rows their units files list or were stored for
     * go, and their files with them (units, pages, read records, finished marks). False when a file stays. Before all
     * that, under the same lock, [retire] is handed every one of [chapters], since a run stopped before it kept a file
     * may have left old answers in the cache alone. Their files are where [keptBy] tells, and the carries still to bring
     * them go too, or a later replay would bring the deleted translation back.
     */
    suspend fun forget(
        chapters: List<TranslatedChapter>,
        retire: suspend (List<TranslatedChapter>) -> Unit = {},
        stop: () -> Unit,
    ): Boolean = forgetting(
        chapters.map { it.key },
        retire = {
            taps.over(chapters.map { it.key })
            retire(chapters)
        },
        stop,
    ) {
        endRenewals(chapters)
        listOf(owed, owedNames).forEach { it.keys.removeAll { (key, _) -> chapters.any { own -> own.key == key } } }
        val carries = pending.all()
        val own = chapters.mapNotNull { it.address()?.let(carries::keptBy) }
        val kept = withOwnFiles(chapters, carries) + own.flatMap { it.at }.map { (type, series, url) ->
            TranslatedSeries.local(type, 0L, series).chapter(0L, "", url)
        }
        cache.forget(files.storedKeys(kept), chapters.map { it.cached })
        // Only once they are gone, or a delete tried again would not know where the rest still is
        val spent = own.flatMap { it.carries }.distinct()
        val left = ownTextsOnlyIn(spent, carries)
        (files.delete(kept) && (left.isEmpty() || files.move(left))).also { if (it) pending.drop(spent) }
    }

    // What is kept of a series itself comes along with any chapter's carry of its rename ([TranslationFiles.move]), so
    // where [spent] are the last of [all] for one it is carried now, or no carry would ever bring it. In the order of
    // [all], so one renamed twice goes the whole way
    private fun ownTextsOnlyIn(
        spent: List<PendingCarry>,
        all: List<PendingCarry>,
    ): List<Pair<TranslatedChapter, TranslatedChapter>> {
        fun PendingCarry.ownTexts() = moved.takeIf { it.fromOwner == it.toOwner && it.fromSeries != it.toSeries }
            ?.let { it.from(type).owner.ownTexts to it.to(type).owner.ownTexts }
        val (now, later) = all.partition { it in spent }
        return now.mapNotNull { it.ownTexts() }.distinct() - later.mapNotNull { it.ownTexts() }.toSet()
    }

    // Those of [chapters] whose address keeps what is theirs, not what a pending carry is still to take away from there
    // for another ([keptBy]). Until then nothing is filed at the rest, read as finished there or deleted from there
    private suspend fun withOwnFiles(
        chapters: List<TranslatedChapter>,
        carries: List<PendingCarry>? = null,
    ): List<TranslatedChapter> {
        val all = carries ?: pending.all()
        return chapters.filter { chapter -> chapter.address()?.let { it in all.keptBy(it).at } ?: true }
    }

    // Null for a chapter of no local series, which no move reaches
    private fun TranslatedChapter.address() = ChapterAddress(series.storedType, seriesUrl, chapterUrl)
        .takeIf { owner == TranslatedSeries.local(it.type, series.rawId, seriesUrl) }

    // Whether [chapter] took an address whose files are still another's. The one leaving may write there until its carry,
    // as a run of it planned before the move does: any other's row is there now, or where a later carry from there leads
    // (the one leaving may have no row left, folded onto one its new series held)
    private suspend fun isBeingLeft(chapter: TranslatedChapter): Boolean {
        val all = pending.all()
        if (withOwnFiles(listOf(chapter), all).isNotEmpty()) return false
        val address = chapter.address() ?: return false
        val leaving = all.filter { it.from == address }
        if (leaving.first().moved.fromOwner != chapter.series.rawId) return true
        val later = leaving.drop(1).map { first ->
            all.fold(first) { at, row -> if (row.id > at.id && row.from == at.to) row else at }.moved
        }
        return (later.map { it.toOwner to it.toUrl } + (chapter.series.rawId to chapter.chapterUrl))
            .any { (owner, url) -> pending.chapterAt(address.type, owner, url) == chapter.chapterId }
    }

    // Merges [entries] and what is [owed] into [chapter]'s units file; false when they did not land there
    private suspend fun file(chapter: TranslatedChapter, to: String, entries: Map<String, String>): Boolean {
        val place = chapter.key to to
        val all = owed[place].orEmpty() + entries
        val filed = all.isEmpty() || (!isBeingLeft(chapter) && files.write(chapter, to, all))
        if (filed) owed -= place else owed[place] = all
        return filed
    }

    // Files what [chapters], of one series, are owed in one write; false while a name stays owed
    private suspend fun fileNames(chapters: Collection<TranslatedChapter>, to: String): Boolean {
        val due = chapters.mapNotNull { chapter -> owedNames[chapter.key to to]?.let { chapter to it } }.toMap()
        val ready = due.filterKeys { !isBeingLeft(it) }
        if (!files.writeNames(ready, to)) return false
        ready.keys.forEach { owedNames -= it.key to to }
        return ready.size == due.size
    }

    private suspend fun namesIn(chapters: List<TranslatedChapter>, to: String, afresh: Boolean = false) =
        files.readNames(chapters, to, afresh)?.also { names ->
            clock.saw(names.byAsked.values.flatten().maxOfOrNull { it.at } ?: 0)
        }

    // When [chapter] was given Translate again in [to], read from the database each time, so none read before a mark is
    // kept over it; what it was answered since is asked for by id, never loaded whole
    private suspend fun renewedAt(chapter: TranslatedChapter, to: String) = cache.renewedAt(chapter.renewedIn(to))

    private suspend fun endRenewals(chapters: List<TranslatedChapter>) =
        chapters.groupBy { it.series }.forEach { (series, own) ->
            cache.endRenewals(series.storedType, series.rawId, own.map { it.chapterUrl })
        }

    // Records [ids] as answered since under [chapter]'s mark in [to], or every mark it has when null, asking first whether it
    // has one, as most have none. A file's debts are its language's alone: under another, finishing one would clear them
    private suspend fun keepRenewed(chapter: TranslatedChapter, ids: Collection<String>, to: String? = null) {
        val (type, entryId, url) = Triple(chapter.series.storedType, chapter.series.rawId, chapter.chapterUrl)
        if (ids.isNotEmpty() && cache.isRenewed(type, entryId, url)) cache.keepRenewed(type, entryId, url, ids, to)
    }

    // Whether [write] to the database landed: a full phone fails it, which costs its caller nothing it has in hand
    private suspend fun written(write: suspend () -> Unit): Boolean = runCatchingCancellable { write() }
        .onFailure { e -> logcat(LogPriority.WARN, e) { "Translations could not be stored" } }.isSuccess

    /**
     * Carries a local move's [moved] chapters' files to where their rows went, under the lock a forget takes, so the two
     * never meet half made. A run of a chapter carried, planned at its old address, keeps nothing
     * more there and is told by [stop], so it plans again where the chapter landed. One no longer pending is left out: a
     * delete or a clear dropped it since the replay read it, and what is at its old address now is another chapter's.
     */
    suspend fun carry(
        type: StoredType,
        moved: List<MovedChapter>,
        stop: (reaches: (TranslatedChapter) -> Boolean) -> Unit,
    ): Boolean = writing.withLock {
        val waiting = pending.all().filter { it.type == type }.mapTo(HashSet()) { it.moved }
        val still = moved.filter { it in waiting }
        val left = still.mapTo(HashSet()) { move -> move.from(type).let { it.owner to it.chapterUrl } }
        end(left.toList())
        stop { (it.owner to it.chapterUrl) in left }
        files.move(still.map { it.from(type) to it.to(type) })
    }

    private suspend fun forgetting(
        keys: List<Any>,
        retire: suspend () -> Unit,
        stop: () -> Unit,
        delete: suspend () -> Boolean,
    ) = writing.withLock {
        retire()
        end(keys)
        stop()
        delete()
    }

    /** Of [chapters], those translated whole into [to], each with its name translated, blank for none. */
    suspend fun finished(chapters: List<TranslatedChapter>, to: String) =
        files.finished(withOwnFiles(chapters), to)

    /**
     * Those of [chapters] a Translate into [to] still has work on: not recorded translated whole, or given Translate again
     * since; all of them while the record cannot be read.
     */
    suspend fun unfinished(chapters: List<TranslatedChapter>, to: String): List<TranslatedChapter> {
        val finished = finished(chapters, to).orEmpty()
        val renewed = chapters.map { it.series }.distinct()
            .associateWith { cache.renewedUrls(it.storedType, it.rawId, to) }
        return chapters.filter { it.chapterId !in finished || it.chapterUrl in renewed.getValue(it.series) }
    }

    /**
     * Whether [chapter] has nothing left to translate into [to] without a tap on it: translated whole, or at its end
     * short of what was answered to no use, which waits for Retry ([Tap.close]).
     */
    suspend fun isSettled(chapter: TranslatedChapter, to: String) = unfinished(listOf(chapter), to).isEmpty() ||
        cache.ofChapter(chapter.cached, SpentAnswers.ROWS).keys.any {
            SpentAnswers.questionOf(it) == SpentAnswers.endOf(to)
        }

    /** Forgets what [chapters] were paid for to no use, as a tap on each asks for it again. */
    suspend fun forgetSpent(chapters: Collection<CachedChapter>) = writing.withLock {
        val _ = written { cache.forgetRows(chapters, SpentAnswers.ROWS) }
    }

    /** Whether [text]'s chapter is translated whole, as [unfinished] tells it. */
    suspend fun isFinished(text: ChapterJobSpec) = unfinished(listOf(text.chapter), text.to).isEmpty()

    val finishedChanges get() = files.finishedChanges

    private companion object {
        val BY_STAMP = compareBy<Pair<Long, String>> { it.first }

        // What a chapter given Translate again was answered since, by kind ([translation_renewed])
        const val PAID = "c:"
        const val FILED = "f:"
        const val PAGE = "p:"
        const val RECORD = "r:"
        const val WRITING = "w:"
    }

    inner class Session internal constructor(private val since: Int) {
        /**
         * [chapter] as a tap remembers its questions by ([TapRecord.at]): another once it was given Translate again or
         * deleted, as each of its questions may then be asked anew, under the tap it is queued with too.
         */
        fun placeOf(chapter: TranslatedChapter) = "${chapter.key}@${endedAt(chapter)}"

        /**
         * What [chapter] was paid for to no use, as a run of it into [to] under [tap] may not ask again: all of it, or
         * what came since where the user tapped the chapter itself, which forgets the rest.
         */
        suspend fun spent(chapter: TranslatedChapter, to: String, tap: Tap): SpentAnswers = writing.withLock {
            val rows = cache.ofChapter(chapter.cached, SpentAnswers.ROWS)
            val before = tap.tappedAt?.let { at -> rows.keys.filter { (spentAt[it] ?: 0) < at } }.orEmpty()
            if (before.isNotEmpty()) written { cache.forget(before, emptyList()) }
            val place = placeOf(chapter)
            val kept = (rows - before.toSet()).entries
                .associate { (key, row) -> SpentAnswers.questionOf(key) to SpentAnswers.answerOf(row) }
            SpentAnswers(place, to, kept) { answers -> keepSpent(chapter, place, answers) }
        }

        // Dropped, as if kept, where Translate again or a delete came since: its questions are asked anew then anyway
        private suspend fun keepSpent(chapter: TranslatedChapter, place: String, answers: Map<String, Unusable>) =
            writing.withLock {
                if (generation != since || placeOf(chapter) != place) return@withLock true
                val rows = answers.entries
                    .associate { (question, answer) ->
                        SpentAnswers.rowKey(chapter.key, question) to SpentAnswers.rowOf(answer)
                    }
                written { cache.put(rows, chapter.cached) }.also {
                    val at = Tap.tick()
                    rows.keys.forEach { spentAt[it] = at }
                }
            }

        /**
         * [keys] as the cache holds them. Reads take no lock, so none waits on a write's folder I/O: what a read finds is
         * only kept again through a write, which is fenced.
         */
        suspend fun get(keys: Collection<String>): Map<String, String> = cache.get(keys)

        /**
         * [keys] as [chapter]'s run into [to] reads them: given Translate again, only the answers paid for it since
         * ([renew]) and those any chapter paid for since.
         */
        suspend fun get(keys: Collection<String>, chapter: TranslatedChapter, to: String): Map<String, String> {
            val at = renewedAt(chapter, to) ?: return cache.get(keys)
            return paidSince(keys, chapter, to, at)
        }

        /** Those of [keys] any chapter was paid for since [at], or [chapter] since Translate again into [to]. */
        suspend fun paidSince(
            keys: Collection<String>,
            chapter: TranslatedChapter,
            to: String,
            at: Long,
        ): Map<String, String> {
            val own = cache.renewedAmong(chapter.renewedIn(to), keys.map { PAID + it }).map { it.removePrefix(PAID) }
            return cache.paidSince(keys, at) + cache.get(own)
        }

        // Given Translate again, a file entry counts only where it was filed since and no answer paid since differs, so
        // an answer paid since replaces the one filed, and a run killed before its file was written loses nothing
        suspend fun read(chapter: TranslatedChapter, to: String): Map<String, String>? {
            // A note is no answer: whether what it names still counts is asked of that
            val at = renewedAt(chapter, to) ?: return files.read(chapter, to)
            val file = files.read(chapter, to) ?: return null
            val paid = paidSince(file.keys, chapter, to, at)
            val filed = cache.renewedAmong(chapter.renewedIn(to), file.keys.map { FILED + it })
            return file.filterKeys { key ->
                KeptNote.isNote(key) || (paid[key]?.let { it == file[key] } ?: (FILED + key in filed))
            }
        }

        /** [keys] of each of its chapters, all of one series and none given Translate again, in as few reads as it can. */
        suspend fun plain(keys: Map<TranslatedChapter, String>): Map<TranslatedChapter, String> {
            val rows = cache.get(keys.values.distinct())
            return keys.mapNotNull { (chapter, key) -> rows[key]?.let { chapter to it } }.toMap()
        }

        /**
         * The names kept for [chapters], all of one series, those not filed yet included ([TranslationFiles.readNames]);
         * null while the folder cannot be read.
         */
        suspend fun names(chapters: List<TranslatedChapter>, to: String, afresh: Boolean = false): KeptNames? {
            val series = chapters.firstOrNull()?.series ?: return KeptNames()
            val kept = namesIn(chapters, to, afresh) ?: return null
            val again = cache.renewedUrls(series.storedType, series.rawId, to)
            val due = chapters.associateWith { owedNames[it.key to to].orEmpty() }.filterValues { it.isNotEmpty() }
            return (kept + due.values.flatten()).copy(
                own = kept.own + due.entries.associate { (chapter, names) ->
                    chapter.chapterId to KeptNames.newest(
                        kept.own[chapter.chapterId].orEmpty().toList() + names.map { it.asked to it.at },
                    )
                },
                since = chapters.filter { it.chapterUrl in again }
                    .mapNotNull { chapter -> renewedAt(chapter, to)?.let { chapter.chapterId to it } }.toMap(),
            )
        }

        /** When an answer paid for now was, later than every Translate again and every name read. */
        suspend fun moment(): Long = clock.after(cache.newestRenewal())

        /**
         * Keeps [names], what a run planned at [stamp] was answered for chapters of one series, in the names files; one
         * the folder refuses, or whose chapter a local move carried away meanwhile, waits in memory for the next write.
         * Nothing of a chapter deleted or given Translate again since. What waits for [alsoDue] goes in too.
         */
        suspend fun writeNames(
            names: Map<TranslatedChapter, NameAnswer>,
            to: String,
            stamp: Long,
            alsoDue: Collection<TranslatedChapter> = emptyList(),
        ) = writeAnswers(
            alsoDue.associateWith {
                emptySet<NameAnswer>()
            } + names.mapValues { setOf(it.value) },
            to,
            stamp,
        )

        /** As [writeNames], several answers for each entry, as a series' own texts are kept; an empty set files its due. */
        suspend fun writeAnswers(answers: Map<TranslatedChapter, Set<NameAnswer>>, to: String, stamp: Long) =
            writing.withLock {
                if (generation != since) return@withLock
                val mine = answers.filterKeys { stamp > endedAt(it) }
                mine.filterValues { it.isNotEmpty() }
                    .forEach { (chapter, own) -> owedNames.merge(chapter.key to to, own) { a, b -> a + b } }
                val _ = fileNames(mine.keys.filter { isCurrent(it, stamp) }, to)
            }

        /** Every [KeptNote] [chapter]'s file in [to] holds, by where it is kept; null while the file cannot be read. */
        suspend fun notes(chapter: TranslatedChapter, to: String): Map<String, String>? =
            files.read(chapter, to)?.filterKeys(KeptNote::isNote)

        /**
         * What [chapter] held before Translate again marked it in [to], [keys] of the cache and its whole file, empty
         * where it is not marked: shown until each is answered anew, never counted as answered, so a failing engine
         * leaves it readable.
         */
        suspend fun previous(keys: Collection<String>, chapter: TranslatedChapter, to: String): Map<String, String>? {
            if (renewedAt(chapter, to) == null) return emptyMap()
            // Null while its file cannot be read, so nothing paid for passes for missing
            val file = files.read(chapter, to) ?: return null
            return cache.get(keys) + file
        }

        /**
         * Page [index] to show while [chapter] keeps none that counts: as it was before Translate again marked it in [to],
         * as [previous] reads a line, else as [writeUnfinishedPage] kept it, since a page read whole is worth more than one
         * from a first reading, newer or not. Unknown where the folder cannot tell, empty bytes for a page left as it was.
         * [gone] as [readPage] takes them.
         */
        suspend fun previousPage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            legacy: String?,
            gone: List<String> = emptyList(),
        ): KeptPage {
            val whole =
                if (renewedAt(chapter, to) == null) KeptPage.None else wholePage(chapter, to, index, key, legacy, gone)
            if (!whole.fold(PageMarks::isAsItWas, { true }, { false })) return whole
            // One left as it was gives way to a first reading that found text on it
            return files.readUnfinishedPage(chapter, to, index, key)
                .orElse(gone) { files.readUnfinishedPage(chapter, to, index, it) }
                .let { if (it == KeptPage.None) whole else it }
        }

        /** Page [index] as a whole reading made it, kept for this chapter or held from before Translate again. */
        suspend fun wholePage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            legacy: String?,
            gone: List<String> = emptyList(),
        ) = files.readPage(chapter, to, index, key)
            .orElse(listOfNotNull(legacy) + gone) { files.readPage(chapter, to, index, it) }

        /** The keys page [index] is kept under ([TranslationFiles.pageKeys]), held from before Translate again too. */
        suspend fun pageKeys(chapter: TranslatedChapter, to: String, index: Int) = files.pageKeys(chapter, to, index)

        /** Page [index]'s read record as [wholePage] finds its file. */
        suspend fun heldRecord(chapter: TranslatedChapter, to: String, index: Int, key: String, legacy: String?) =
            files.readRecord(chapter, to, index, key)
                .orElse(listOfNotNull(legacy)) { files.readRecord(chapter, to, index, it) }

        /** Keeps page [index] lettered from a first reading alone, by [writePage]'s rules but never as a page kept. */
        suspend fun writeUnfinishedPage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            stamp: Long,
            decision: String,
            bytes: ByteArray,
        ): PageWrite = keepPage(chapter, to, stamp, decision, null) {
            files.writeUnfinishedPage(chapter, to, index, key, bytes, it)
        }

        /**
         * Stores [entries] no chapter owns (a title), dropped after Clear translations; false when dropped, and as
         * [put] fails.
         */
        suspend fun put(entries: Map<String, String>): Boolean = writing.withLock {
            (generation == since).also { if (it && !written { cache.put(entries) }) throw notStored() }
        }

        /**
         * Stores [entries] as [chapter]'s, while its run, planned at [stamp], [isCurrent]; false when dropped. Planned
         * before a local move carried the chapter away, and ended by nothing else, they are kept for their text alone:
         * the user discarded nothing, and the run planned at the new address finds them free. Kept with the time paid,
         * they are new to every chapter Translate again marked before, which a run waiting on the same text reads.
         * Throws STORAGE_FAILED where the database takes nothing (the phone is full): the caller has them in hand still.
         */
        suspend fun put(entries: Map<String, String>, chapter: TranslatedChapter, stamp: Long): Boolean =
            store(entries, chapter, stamp, paid = true)

        /** [put] for answers found kept elsewhere (a file, an old key): new to no chapter Translate again marked. */
        suspend fun refile(entries: Map<String, String>, chapter: TranslatedChapter, stamp: Long): Boolean =
            store(entries, chapter, stamp, paid = false)

        private suspend fun store(
            entries: Map<String, String>,
            chapter: TranslatedChapter,
            stamp: Long,
            paid: Boolean,
        ) = writing.withLock {
            val tag = when {
                isCurrent(chapter, stamp) -> chapter.cached
                generation == since && stamp > endedAt(chapter) -> null
                else -> return@withLock false
            }
            if (!paid) return@withLock written { cache.put(entries, tag) }
            val whole = written {
                cache.putPaid(entries, tag, moment())
                keepRenewed(chapter, entries.keys.map { PAID + it })
            }
            whole || throw notStored()
        }

        private fun notStored() =
            TranslationFailure("The answers could not be stored", TranslationResult.ErrorCode.STORAGE_FAILED)

        /** Merges [entries] into [chapter]'s file while its run [isCurrent]. */
        suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>, stamp: Long) =
            writing.withLock {
                if (isCurrent(chapter, stamp)) {
                    // Noted as owed to the file before the write and filed once it holds them, so a mark ends only once every
                    // write since landed ([endRenewal]), a failed one and one a kill cut short included
                    val _ = written { keepRenewed(chapter, entries.keys.map { WRITING + it }, to) }
                    if (file(chapter, to, entries)) {
                        val _ = written { keepRenewed(chapter, entries.keys.map { FILED + it }, to) }
                    }
                }
            }

        /**
         * True when the record changed or a Translate again mark in [to] ended, either being news to a reader showing the
         * chapter short; false when its run is no longer [isCurrent], so Delete translation or Translate again during the
         * name's request is not undone by the run they stopped, and while the folder still refuses a line or a name it is [owed].
         */
        suspend fun finish(chapter: TranslatedChapter, to: String, name: String?, stamp: Long): Boolean =
            writing.withLock {
                if (!isCurrent(chapter, stamp)) return@withLock false
                val filed = listOf(file(chapter, to, emptyMap()), fileNames(listOf(chapter), to))
                if (false in filed) return@withLock false
                val changed = !isBeingLeft(chapter) && files.finish(chapter, to, name)
                endRenewal(chapter, to) || changed
            }

        /** [finish] for a chapter in the reading language, which records nothing: its Translate again mark alone ends. */
        suspend fun endRenewal(chapter: TranslatedChapter, to: String, stamp: Long): Boolean =
            writing.withLock { isCurrent(chapter, stamp) && endRenewal(chapter, to) }

        /**
         * Ends [chapter]'s mark in [to] as it is whole again, true when one ended. Only once every answer a run since wrote
         * to its units file, its own and another chapter's it read, is there: one not filed yet (the write failed, a kill cut
         * it short, or its name's write or another page's landed after) is filed from the cache first, or the file's old
         * lines would beat it once the mark ended. Kept while one cannot be filed, or the cache lost it, so the next run tries
         * again. Held in the database, so a restart keeps the debt.
         */
        private suspend fun endRenewal(chapter: TranslatedChapter, to: String): Boolean {
            if (renewedAt(chapter, to) == null) return false
            var ended = false
            val _ = written { ended = endMark(chapter, to) }
            return ended
        }

        private suspend fun endMark(chapter: TranslatedChapter, to: String): Boolean {
            val marked = chapter.renewedIn(to)
            val given = cache.renewedWith(marked, WRITING).map { it.removePrefix(WRITING) }
            val filed = cache.renewedAmong(marked, given.map { FILED + it }).mapTo(HashSet()) { it.removePrefix(FILED) }
            val (notes, owed) = given.filter { it !in filed }.partition(KeptNote::isNote)
            if (owed.isNotEmpty()) {
                val rows = cache.get(owed)
                if (rows.size < owed.size || !file(chapter, to, rows)) return false
                keepRenewed(chapter, rows.keys.map { FILED + it }, to)
            }
            // No cache holds a note, so the chapter's next run writes one its file refused. Until then an old note there would
            // show the translation before this one, where the file still holds it
            if (notes.isNotEmpty()) {
                val file = files.read(chapter, to) ?: return false
                if (notes.any { KeptNote.of(file[it])?.key.let { old -> old in file && old !in given } }) return false
            }
            cache.endRenewal(marked)
            return true
        }

        /**
         * Page [index] of [chapter] kept under [key], else under [legacy], its key from before pages were keyed by what
         * was sent, which is then kept under [key] in its place, as it was paid for, by [writePage]'s rules for a run planned
         * at [stamp] under [decision]: one a delete or a later plan of the page replaced keeps nothing. Else under one of
         * [gone], its keys while a font since gone was there, and left under it: kept under [key], the bundled font's, a
         * page lettered in the gone one would pass for the bundled one's for good.
         */
        suspend fun readPage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            legacy: String? = null,
            stamp: Long = Long.MIN_VALUE,
            decision: String = "",
            gone: List<String> = emptyList(),
        ): KeptPage {
            suspend fun under(key: String, orElse: suspend (KeptPage) -> KeptPage = { it }) =
                renewed(chapter, to, pageId(index, key)) { files.readPage(chapter, to, index, key) }
                    ?: orElse(files.readPage(chapter, to, index, key))
            return under(key) { found ->
                found.orElse(listOfNotNull(legacy)) { old ->
                    files.readPage(chapter, to, index, old).also { found ->
                        found.fold({ it }, { null }, { null })?.let { bytes ->
                            val _ =
                                keepPage(chapter, to, stamp, decision, pageId(index, key)) {
                                    files.writePage(chapter, to, index, key, bytes, it)
                                }
                        }
                    }
                }
            }.orElse(gone) { under(it) }
        }

        /** Keeps page [index] of [chapter], made under [decision], while its run [isCurrent]; else SUPERSEDED. */
        suspend fun writePage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            stamp: Long,
            decision: String,
            bytes: ByteArray,
        ): PageWrite = keepPage(chapter, to, stamp, decision, pageId(index, key)) {
            files.writePage(chapter, to, index, key, bytes, it)
        }

        /** Page [index]'s read record under [key], else under [legacy], by [readPage]'s rules. */
        suspend fun readRecord(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            legacy: String? = null,
            stamp: Long = Long.MIN_VALUE,
            decision: String = "",
        ) =
            renewed(chapter, to, recordId(index, key)) { files.readRecord(chapter, to, index, key) }
                ?: files.readRecord(
                    chapter,
                    to,
                    index,
                    key,
                ).orElse(listOfNotNull(legacy)) { old ->
                    files.readRecord(chapter, to, index, old).also { found ->
                        found.fold({ it }, { null }, { null })?.let { bytes ->
                            val _ =
                                keepPage(chapter, to, stamp, decision, recordId(index, key)) {
                                    files.writeRecord(chapter, to, index, key, bytes, it)
                                }
                        }
                    }
                }

        /** Keeps page [index]'s read record by [writePage]'s rules, so a superseded run keeps none. */
        suspend fun writeRecord(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            stamp: Long,
            decision: String,
            bytes: ByteArray,
        ): PageWrite = keepPage(chapter, to, stamp, decision, recordId(index, key)) {
            files.writeRecord(chapter, to, index, key, bytes, it)
        }

        // This page, or where none is kept the first of [keys] that has one or cannot tell
        private suspend fun KeptPage.orElse(keys: List<String>, read: suspend (String) -> KeptPage): KeptPage {
            var found = this
            for (key in keys) if (found == KeptPage.None) found = read(key)
            return found
        }

        // Asked under the series' lock too, which a forget's file delete takes; [id] counts it as answered since
        // Translate again, null for what is only shown
        private suspend fun keepPage(
            chapter: TranslatedChapter,
            to: String,
            stamp: Long,
            decision: String,
            id: String?,
            write: suspend (isCurrent: () -> Boolean) -> PageWrite,
        ): PageWrite = writing.withLock {
            val current = {
                isCurrent(chapter, stamp) &&
                    plannedPages[chapter.key to to]?.second.let { it == null || it == decision }
            }
            // Ended first, or a run its chapter's carry stopped would fail as a storage that takes nothing
            if (!current()) return@withLock PageWrite.SUPERSEDED
            if (isBeingLeft(chapter)) return@withLock PageWrite.NOT_STORED
            write(current).let {
                // Not noted as kept since, a chapter given Translate again would not count it
                val counts = it != PageWrite.KEPT || written { keepRenewed(chapter, listOfNotNull(id)) }
                if (counts) it else PageWrite.NOT_STORED
            }
        }

        // A chapter given Translate again into [to] reads only a page or record kept for it since, by id, and never one from
        // before pages were keyed by what was sent; null where it was not
        private suspend fun renewed(
            chapter: TranslatedChapter,
            to: String,
            id: String,
            read: suspend () -> KeptPage,
        ): KeptPage? {
            renewedAt(chapter, to) ?: return null
            return if (cache.renewedAmong(chapter.renewedIn(to), listOf(id)).isEmpty()) KeptPage.None else read()
        }

        private fun pageId(index: Int, key: String) = "$PAGE$index\u0000$key"

        private fun recordId(index: Int, key: String) = "$RECORD$index\u0000$key"

        /**
         * Whether a run of [chapter], planned at [stamp], may still keep what it made: no Clear translations since
         * this session began and no forget of the chapter or its series since the plan; a page or its record asks too
         * that no later plan of the chapter's pages replaced its decision (one never planned this run has none to
         * lose). Every write asks this one rule under [writing], so none keeps what Clear, Delete or Translate again
         * ended.
         */
        private fun isCurrent(chapter: TranslatedChapter, stamp: Long): Boolean =
            generation == since && !isEnded(chapter, stamp)
    }
}

// A local move's chapter where it was and where it went, as the storage folder finds them; its id and name name no file
private fun MovedChapter.from(type: StoredType) =
    TranslatedSeries.local(type, fromOwner, fromSeries).chapter(0L, "", fromUrl)

private fun MovedChapter.to(type: StoredType) = TranslatedSeries.local(type, toOwner, toSeries).chapter(0L, "", toUrl)

private fun TranslatedChapter.renewedIn(to: String) =
    RenewedChapter(series.storedType, series.rawId, chapterUrl, to)
