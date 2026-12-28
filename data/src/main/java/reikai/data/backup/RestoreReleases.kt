package reikai.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import kotlinx.serialization.json.Json
import reikai.data.MAX_SQL_IDS_PER_QUERY
import reikai.data.chapterNameFold
import reikai.data.readInChunks
import reikai.domain.backup.ReleaseActivity
import reikai.domain.backup.ReleaseDecision
import reikai.domain.backup.ReleaseInfo
import reikai.domain.backup.ReleaseInput
import reikai.domain.backup.ReleaseLabel
import reikai.domain.backup.RestoredChapterState
import reikai.domain.backup.foldBackup
import reikai.domain.backup.restoredHistoryValues
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.backedUpCopyMarks
import reikai.domain.chapter.backedUpOverrides
import reikai.domain.chapter.chapterNumberKey
import reikai.domain.chapter.validCoverage
import reikai.domain.library.StoredType
import reikai.domain.novel.model.NovelChapter
import reikai.domain.readinglog.isLoggableSession
import tachiyomi.data.Database
import tachiyomi.domain.backup.model.RestoredHistory
import kotlin.time.Instant

/** Only these chapter positions may enter the older URL-based merge. */
class ReleaseSelection internal constructor(
    val active: Map<Int, String>,
    private val disputed: Set<String>,
    private val keyedActivity: Set<String>,
    private val protected: Map<String, Set<String>>,
) {
    fun safe(url: String) = url !in disputed

    internal val skipped = mutableSetOf<String>()

    fun legacyActivity(url: String) = url !in keyedActivity && legacyAddress(url)

    fun legacyAddress(url: String): Boolean {
        if (safe(url)) return true
        skipped += url
        return false
    }

    fun canSeedHistory() = disputed.isEmpty()

    suspend fun restoreEdits(
        type: StoredType,
        owner: Long,
        inputs: List<ReleaseInput>,
        overrides: ChapterNumberOverrideRepository,
        marks: ChapterCopyMarkRepository,
    ) {
        val allowed = active.mapNotNull { (index, url) ->
            val input = inputs[index]
            if (input.info.sourceNumber == null && input.info.copyMark == null) return@mapNotNull null
            if (input.url == url) input else input.copy(url = url)
        }
        overrides.restore(
            type,
            owner,
            backedUpOverrides(allowed, { it.url }, { it.number }, { it.info.sourceNumber })
                .filter { canRestore(it.url, "number") },
        )
        val copies = backedUpCopyMarks(allowed, { it.url }, { it.info.copyMark })
        marks.restore(
            type,
            copies.filterKeys { canRestore(it, "copy") }.map { (url, mark) -> ChapterCopyMark(owner, url, mark) },
        )
    }

    private fun canRestore(url: String, field: String) = protected[url]?.contains(field) != true
}

private data class Match(val index: Int, val input: ReleaseInput, val device: StoredRelease?) {
    val url = device?.url ?: input.url
    val retained = (device?.info ?: input.info).unavailableAt != null
}

/** Keep an old address as evidence only. A backup cannot instruct the device to move a chapter. */
private class Ownership(
    rows: List<StoredRelease>,
    inputs: List<ReleaseInput>,
    foreignKeys: Set<String>,
    activity: List<ReleaseActivity>,
) {
    val disputed = mutableSetOf<String>()
    val rejected = mutableSetOf<String>()
    val rejectedUrls = mutableSetOf<String>()
    val matches: List<Match>
    val selection: ReleaseSelection
    val canReuseRows: Boolean
    var conflicts = 0

    init {
        val keyed = rows.filter { it.info.key.isNotEmpty() }.associateBy { it.info.key }
        activity.forEach { record ->
            val current = keyed[record.key]
            if (record.unsafe) disputed += record.url
            if (current != null && current.url != record.url) {
                disputed += current.url
                disputed += record.url
            }
        }
        val active = rows.filter { it.info.unavailableAt == null }.associateBy { it.url }
        val claims = inputs.filter { it.info.key.isNotEmpty() }.groupingBy { it.info.key }.eachCount()
        val activeClaims = inputs.filter { it.info.unavailableAt == null }.groupBy { it.url }
        rows.forEach {
            if (it.info.unsafe) disputed += it.url
            disputed += it.info.aliases
        }
        inputs.forEach {
            val known = keyed[it.info.key]
            if (known != null && known.url != it.url) {
                disputed += known.url
                disputed += it.url
            }
            if (it.info.unsafe || it.info.unavailableAt != null) disputed += it.url
            disputed += it.info.aliases
        }
        val collisions = activeClaims.filterValues { copies ->
            val device = active[copies.first().url]
            val incompatible = device != null && copies.any { device.info.contradicts(it.info) }
            copies.size > 1 && (
                incompatible || copies.any { it.info.key.isNotEmpty() } ||
                    copies.mapNotNull { it.info.number }.distinct().size > 1 ||
                    copies.mapNotNull { it.info.volume }.distinct().size > 1 ||
                    copies.mapNotNull { it.info.language }.distinct().size > 1
                )
        }.keys
        val candidates = inputs.mapIndexedNotNull { index, input ->
            val info = input.info
            val key = info.key
            val found = keyed[key]
            val current = active[input.url]
            val retained = info.unavailableAt != null
            val target = found ?: current.takeUnless { retained }
            val blocked = when {
                key.isNotEmpty() && key.isBlank() -> true
                key in foreignKeys || (key.isNotEmpty() && claims[key] != 1) -> true
                !retained && input.url in collisions -> true
                found != null -> found.info.contradicts(info)
                retained -> key.isBlank()
                input.url in disputed && (key.isBlank() || current != null) -> true
                current == null -> false
                current.info.contradicts(info) -> true
                key.isEmpty() -> false
                else -> !current.canAdopt(key, input.name, info.sourceNumber ?: input.number)
            }
            if (blocked) {
                reject(input)
                null
            } else {
                Match(index, input, target)
            }
        }
        val doubleClaims = candidates.filterNot { it.retained }.groupBy { it.url }
            .filterValues { group -> group.size > 1 && group.any { it.input.info.key.isNotEmpty() } }.keys
        matches = candidates.filter {
            if (!it.retained && it.url in doubleClaims) {
                reject(it.input)
                false
            } else {
                true
            }
        }
        val protected = active.filterValues { it.info.decisions.isNotEmpty() }
            .mapValues { (_, row) -> row.info.decisions.mapTo(mutableSetOf()) { it.field } }
        val selected = matches.filterNot { it.retained }.associate { it.index to it.url }
        selection = ReleaseSelection(selected, disputed, activity.mapTo(mutableSetOf()) { it.url }, protected)

        // The active merge can change progress. Only decisions and retained copies need that new state.
        // An unknown history key can also depend on a number corrected during the merge.
        canReuseRows = matches.size == inputs.size && rows.none { it.info.decisions.isNotEmpty() } &&
            activity.all { it.key in keyed } && matches.all {
                !it.retained && it.url == it.input.url && it.input.info.key.isNotEmpty() &&
                    it.device?.info == it.input.info
            }
    }

    private fun reject(input: ReleaseInput) {
        disputed += input.url
        rejected += input.info.key
        rejectedUrls += input.url
        conflicts++
    }
}

// Two devices can each back up the same pre-key library. Only locally minted keys can
// take this path, after ruling out former addresses, reuse, competing claims and conflicting facts.
private val generatedKey = Regex("r:[0-9a-f]{32}")

private fun StoredRelease.canAdopt(key: String, otherName: String, otherNumber: Double): Boolean {
    if (info.key.isNotEmpty() && (!generatedKey.matches(info.key) || !generatedKey.matches(key))) return false
    if (name.isBlank() || name != otherName) return false
    val source = info.sourceNumber ?: number
    if (!source.isFinite() || !otherNumber.isFinite()) return false
    if (source == otherNumber) return true
    // A legacy float can match its precise counterpart, never two different precise values.
    val rounded = chapterNumberKey(source).toDouble()
    return rounded == chapterNumberKey(otherNumber).toDouble() && (source == rounded || otherNumber == rounded)
}

private fun StoredRelease.acceptsActivity(key: String, label: ReleaseLabel?, known: Boolean): Boolean {
    if (label == null) return known || info.key.isEmpty()
    if (info.contradicts(ReleaseInfo(volume = label.volume, number = label.number, language = label.language))) {
        return false
    }
    return known || canAdopt(key, label.name, label.sourceNumber)
}

private fun ReleaseInfo.contradicts(other: ReleaseInfo) =
    (volume != null && other.volume != null && volume != other.volume) ||
        (number != null && other.number != null && number != other.number) ||
        (language != null && other.language != null && language != other.language)

suspend fun <T> ReleaseBackupStore.restoreReleases(
    type: StoredType,
    owner: Long,
    inputs: List<ReleaseInput>,
    activity: List<ReleaseActivity>,
    report: (Int) -> Unit,
    insertRetained: suspend (Int, Long) -> Long,
    restoreActive: suspend (ReleaseSelection) -> T,
): T = database.transactionWithResult {
    val queries = database.release_referenceQueries
    queries.beginRestore()
    val stored = rows(type, listOf(owner))
    val keys = (inputs.map { it.info.key } + activity.map { it.key }).filterTo(mutableSetOf()) { it.isNotBlank() }
    keys.removeAll(stored.map { it.info.key }.toSet())
    val foreign = readInChunks(keys) {
        when (type) {
            StoredType.MANGA -> queries.claimedMangaKeys(it)
            StoredType.NOVELS -> queries.claimedNovelKeys(it)
        }.awaitAsList()
    }.toSet()
    val ownership = Ownership(stored, inputs, foreign, activity)
    val retainedIds = ownership.matches.filter { it.retained && it.device == null }.associate {
        it.index to insertRetained(it.index, checkNotNull(it.input.info.unavailableAt))
    }
    val result = restoreActive(ownership.selection)
    val updated = if (ownership.canReuseRows) stored else rows(type, listOf(owner))
    val byId = updated.associateBy { it.id }
    val byUrl = updated.filter { it.info.unavailableAt == null }.associateBy { it.url }
    val byKey = updated.filter { it.info.key.isNotEmpty() }.associateBy { it.info.key }.toMutableMap()
    val writer = ReleaseWriter(database, type, owner)
    val claimed = mutableSetOf<Long>()
    ownership.matches.forEach { match ->
        val id = match.device?.id ?: retainedIds[match.index]
        val row = if (id == null) byUrl[match.url] else byId[id]
        if (row != null) {
            val info = match.input.info
            claimed += row.id
            if (info.key.isNotEmpty()) byKey[info.key] = row
            writer.merge(match, row)
        }
    }
    // A local-file tombstone can settle without an accompanying chapter in the backup.
    for (prior in stored) {
        if (prior.id !in claimed && prior.info.decisions.isNotEmpty()) {
            byId[prior.id]?.let { writer.protectUnlisted(prior, it) }
        }
    }
    if (activity.isNotEmpty()) {
        val history = history(type, listOf(owner))
        val unique = activity.groupingBy { it.key }.eachCount()
        val urlClaims = activity.groupingBy { it.url }.eachCount()
        activity.forEach { record ->
            val known = byKey[record.key]
            val row = known ?: byUrl[record.url]?.takeIf {
                it.id !in claimed && urlClaims[record.url] == 1 && !record.unsafe &&
                    record.url !in ownership.disputed
            }
            if (row == null || record.key.isBlank() || unique[record.key] != 1 ||
                record.key in foreign || record.key in ownership.rejected ||
                !row.acceptsActivity(record.key, record.label, known != null)
            ) {
                if (record.key !in ownership.rejected) ownership.conflicts++
            } else {
                if (known == null && row.info.key.isEmpty()) writer.putKey(row.id, record.key)
                if (record.url != row.url) writer.alias(row.id, record.url)
                writer.restoreActivity(row.id, record, history[row.id])
            }
        }
    }
    writer.flushKeys()
    queries.endRestore()
    val skipped = ownership.selection.skipped.count { it !in ownership.rejectedUrls }
    val conflicts = ownership.conflicts + writer.conflicts + skipped
    if (conflicts > 0) afterCommit { report(conflicts) }
    result
}

private class ReleaseWriter(val db: Database, type: StoredType, val owner: Long) {
    private val q = db.release_referenceQueries
    private val manga = type == StoredType.MANGA
    var conflicts = 0

    // Only accepted claims reach this buffer. Keep the same uniqueness checks and transaction as single inserts.
    private val pendingKeys = mutableMapOf<Long, String>()

    suspend fun putKey(id: Long, key: String) {
        if (!generatedKey.matches(key)) {
            if (manga) q.putMangaKey(id, key) else q.putNovelKey(id, key)
            return
        }
        check(pendingKeys.put(id, key) == null)
        if (pendingKeys.size == MAX_SQL_IDS_PER_QUERY) flushKeys()
    }

    suspend fun flushKeys() {
        if (pendingKeys.isEmpty()) return
        val pairs = Json.encodeToString(pendingKeys)
        if (manga) q.putMangaKeys(pairs) else q.putNovelKeys(pairs)
        pendingKeys.clear()
    }

    suspend fun alias(id: Long, url: String) {
        if (manga) q.putMangaAlias(id, url) else q.putNovelAlias(id, url)
    }

    suspend fun protectUnlisted(prior: StoredRelease, row: StoredRelease) {
        if (row.state == prior.state) return
        var state = row.state
        for (edit in prior.info.decisions) {
            when (edit.field) {
                "read" -> state = state.copy(read = prior.state.read, progress = prior.state.progress)
                "bookmark" -> state = state.copy(bookmark = prior.state.bookmark)
            }
        }
        updateState(row, state)
    }

    suspend fun merge(match: Match, row: StoredRelease) {
        val id = row.id
        val incoming = match.input.info
        val local = match.device?.info
        if (incoming.key.isNotEmpty() && row.info.key.isEmpty()) {
            putKey(id, incoming.key)
        }
        val volume = local?.volume ?: incoming.volume
        val exact = local?.number ?: incoming.number
        val language = local?.language ?: incoming.language
        var source = if (match.retained) local?.sourceNumber ?: incoming.sourceNumber else null
        if (incoming.key.isNotBlank() && (incoming.aliases.isNotEmpty() || match.input.url != row.url)) {
            val aliases = incoming.aliases + match.input.url
            aliases.filter { it.isNotBlank() && it != row.url }.distinct().forEach {
                alias(id, it)
            }
        }
        if (!match.retained && incoming.decisions.isEmpty() && local?.decisions.isNullOrEmpty() &&
            volume == local?.volume && exact == local?.number && language == local?.language
        ) {
            return
        }
        val old = match.device
        var state = if (match.retained) row.state.foldBackup(match.input.state) else row.state
        val edits = local?.decisions.orEmpty().associateBy { it.field }.toMutableMap()
        // Restoring a local file can settle a newer coverage decision after the initial snapshot.
        row.info.decisions.firstOrNull { it.field == "coverage" }?.let { edits[it.field] = it }
        for ((field, choices) in incoming.decisions.groupBy { it.field }) {
            val edit = choices.singleOrNull()
            if (edit == null || !edit.valid(match.input)) {
                conflicts++
                continue
            }
            val prior = edits[field]
            if (prior != null && (prior.origin != edit.origin || prior.revision >= edit.revision)) {
                if (prior.origin != edit.origin || prior.revision == edit.revision) {
                    if (prior.value != edit.value || prior.cleared != edit.cleared) conflicts++
                }
                continue
            }
            if (prior == null && old != null && old.unorderedConflict(edit)) {
                conflicts++
                continue
            }
            val reset = if (edit.cleared) 1L else 0L
            if (manga) {
                q.putMangaDecision(id, field, reset, edit.value, edit.origin, edit.revision)
            } else {
                q.putNovelDecision(id, field, reset, edit.value, edit.origin, edit.revision)
            }
            edits[field] = edit
            if (!match.retained) project(edit, row, old, incoming)
        }
        if (match.retained) {
            edits["number"]?.let { edit ->
                val original = local?.sourceNumber ?: old?.number ?: incoming.sourceNumber ?: row.number
                source = original.takeUnless { edit.cleared }
                val number = if (edit.cleared) original else checkNotNull(edit.value).toDouble()
                if (number != row.number) updateNumber(id, number)
            }
        }
        if (volume != local?.volume || exact != local?.number || language != local?.language ||
            (match.retained && source != local?.sourceNumber)
        ) {
            if (manga) {
                q.putMangaFacts(id, volume, exact, language, source)
            } else {
                q.putNovelFacts(id, volume, exact, language, source)
            }
        }
        val reading = edits["read"]
        if (reading != null) {
            val read = reading.value == "1"
            val progress = when {
                read -> state.progress
                local?.decisions?.contains(reading) != true -> match.input.state.progress
                incoming.decisions.singleOrNull { it.field == "read" } == reading && reading.valid(match.input) ->
                    maxOf(checkNotNull(old).state.progress, match.input.state.progress)
                else -> checkNotNull(old).state.progress
            }
            state = state.copy(read = read, progress = progress)
        }
        edits["bookmark"]?.let { state = state.copy(bookmark = it.value == "1") }
        updateState(row, state)
        if (!manga && match.retained && match.input.words > 0L) {
            db.reading_paceQueries.keepNovelWords(id, match.input.words)
        }
    }

    private suspend fun updateState(row: StoredRelease, state: RestoredChapterState) {
        if (state == row.state) return
        if (manga) {
            q.restoreMangaState(state.read, state.bookmark, state.progress.toInt(), row.id)
        } else {
            q.restoreNovelState(state.read, state.bookmark, state.progress, row.id)
        }
    }

    private suspend fun updateNumber(id: Long, number: Double) {
        if (manga) q.restoreMangaNumber(number, id) else q.restoreNovelNumber(number, id)
    }

    private suspend fun project(edit: ReleaseDecision, row: StoredRelease, old: StoredRelease?, info: ReleaseInfo) {
        val url = row.url
        when (edit.field) {
            "copy" -> with(db.chapter_copy_markQueries) {
                val value = edit.value?.toLongOrNull()
                when {
                    edit.cleared && manga -> deleteManga(owner, url)
                    edit.cleared -> deleteNovel(owner, url)
                    manga -> upsertManga(owner, url, value)
                    else -> upsertNovel(owner, url, value)
                }
            }
            "number" -> with(db.chapter_number_overrideQueries) {
                val source = old?.info?.sourceNumber ?: old?.number ?: info.sourceNumber
                if (edit.cleared) {
                    if (manga) {
                        clearMangaChapterNumber(owner, url)
                        deleteManga(owner, url)
                    } else {
                        clearNovelChapterNumber(owner, url)
                        deleteNovel(owner, url)
                    }
                } else {
                    val number = checkNotNull(edit.value).toDouble()
                    if (manga) {
                        upsertManga(owner, url, number, checkNotNull(source))
                    } else {
                        upsertNovel(owner, url, number, checkNotNull(source))
                    }
                    if (row.number != number) updateNumber(row.id, number)
                }
            }
        }
    }

    suspend fun restoreActivity(id: Long, record: ReleaseActivity, stored: ReleaseBackupStore.History?) {
        record.duration?.let { duration ->
            val backup = RestoredHistory(record.url, record.readAt?.let(Instant::fromEpochMilliseconds), duration)
            val (time, ms) = restoredHistoryValues(backup, stored?.time, stored?.duration ?: 0L)
            if (manga) {
                db.historyQueries.restoreHistory(time, ms, id)
            } else {
                db.novel_historyQueries.restoreHistory(id, time, ms)
                if (record.listened > 0) db.reading_paceQueries.keepNovelListened(id, record.listened.coerceAtMost(ms))
            }
        }
        record.sessions.filter { isLoggableSession(Instant.fromEpochMilliseconds(it.endedAt), it.duration) }
            .forEach {
                if (manga) {
                    db.reading_sessionQueries.insertManga(id, it.endedAt, it.duration)
                } else {
                    db.reading_sessionQueries.insertNovel(id, it.endedAt, it.duration)
                }
            }
    }
}

private fun ReleaseDecision.valid(input: ReleaseInput): Boolean {
    if (origin.isBlank() || revision <= 0L || (cleared && value != null)) return false
    return when (field) {
        "read" -> value == if (input.state.read) "1" else "0"
        "bookmark" -> value == if (input.state.bookmark) "1" else "0"
        "coverage" -> validCoverage()
        "copy" -> if (cleared) {
            input.info.copyMark == null
        } else {
            (value?.toLongOrNull() ?: if (value == null) 0L else return false) == input.info.copyMark
        }
        "number" -> if (cleared) {
            input.info.sourceNumber == null
        } else {
            input.info.sourceNumber?.isFinite() == true && value?.toDoubleOrNull() == input.number
        }
        else -> false
    }
}

private fun StoredRelease.unorderedConflict(edit: ReleaseDecision) = when (edit.field) {
    "read" -> (state.read || state.progress > 0L) && edit.value == "0"
    "bookmark" -> state.bookmark && edit.value == "0"
    "coverage" -> false // The decision is the only stored value. No legacy mark can conflict.
    "copy" -> info.copyMark != null && (edit.cleared || info.copyMark != (edit.value?.toLongOrNull() ?: 0L))
    "number" -> info.sourceNumber != null && (edit.cleared || number != edit.value?.toDoubleOrNull())
    else -> true
}

suspend fun ReleaseBackupStore.retainNovel(chapter: NovelChapter, at: Long): Long = with(chapter) {
    database.novel_chaptersQueries.restoreRetained(
        novelId, url, name, read, bookmark, lastTextProgress, chapterNumber, sourceOrder, dateFetch, dateUpload,
        page, scanlator, rawChapterNumber, chapterNameFold(name), scanlators, at,
    ).awaitAsOne()
}
