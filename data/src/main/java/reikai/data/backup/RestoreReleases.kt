package reikai.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import kotlinx.serialization.json.Json
import reikai.data.MAX_SQL_IDS_PER_QUERY
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapterNameFold
import reikai.data.readInChunks
import reikai.data.toDbValue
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
import reikai.domain.chapter.ChapterPosition
import reikai.domain.chapter.ChapterTombstone
import reikai.domain.chapter.WrittenLabel
import reikai.domain.chapter.backedUpCopyMarks
import reikai.domain.chapter.backedUpOverrides
import reikai.domain.chapter.chapterNumberKey
import reikai.domain.chapter.installmentChanged
import reikai.domain.chapter.positionsShifted
import reikai.domain.chapter.sameChapterAtAddress
import reikai.domain.chapter.validCoverage
import reikai.domain.library.StoredType
import reikai.domain.novel.model.NovelChapter
import reikai.domain.readinglog.isLoggableSession
import tachiyomi.data.Database
import tachiyomi.data.JsonStringListColumnAdapter
import tachiyomi.domain.backup.model.RestoredHistory
import kotlin.time.Instant

/** Only these chapter positions may enter the older URL-based merge. */
class ReleaseSelection internal constructor(
    val active: Map<Int, String>,
    private val disputed: Set<String>,
    private val keyedActivity: Set<String>,
    private val repairs: Map<String, String>,
    private val protected: Map<String, Set<String>>,
    private val live: Map<String, StoredRelease>,
    private val missing: Map<String, MissingFile>,
    removed: List<ChapterTombstone>,
    blocked: Set<String>,
) {
    fun safe(url: String) = url !in disputed

    internal val skipped = blocked.toMutableSet()
    val tombstones = removed.filterNot { it.url in blocked }.mapNotNull(::tombstone)

    fun legacyActivity(url: String) = url !in keyedActivity && legacyAddress(url)

    fun activityAddress(url: String): String? =
        repairs[url] ?: url.takeIf { legacyActivity(it) }

    fun legacyAddress(url: String): Boolean {
        if (safe(url)) return true
        skipped += url
        return false
    }

    // Compare imported decisions with the device before merging the backup's active rows.
    // A reset captured on this device while the file was missing still settles normally.
    private fun tombstone(removed: ChapterTombstone): ChapterTombstone? {
        if (!legacyAddress(removed.url)) return null
        val prior = live[removed.url]?.state ?: missing[removed.url]?.state ?: return removed
        val flags = removed.flags.filterNot { edit ->
            canRestore(removed.url, edit.field) && prior.rejectsReset(edit)
        }
        if (flags.size == removed.flags.size) return removed
        skipped += removed.url
        return removed.copy(flags = flags)
    }

    fun canSeedHistory() = disputed.isEmpty()

    // A local number correction survives deletion by address.
    suspend fun returningNumbers(
        type: StoredType,
        owner: Long,
        overrides: ChapterNumberOverrideRepository,
    ): Map<Int, Double> {
        if (missing.isEmpty()) return emptyMap()
        val returning = active.filterValues { it in missing }
        if (returning.isEmpty()) return emptyMap()
        val local = overrides.getByOwner(type, owner)
        return buildMap {
            for ((index, url) in returning) local[url]?.let { put(index, it.number) }
        }
    }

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
            if (input.info.differentKey(live[url]?.info?.key ?: missing[url]?.key)) return@mapNotNull null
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

private fun sameSourceNumber(a: Double, b: Double): Boolean {
    val rounded = chapterNumberKey(a).toDouble()
    return a == b || (rounded == chapterNumberKey(b).toDouble() && (a == rounded || b == rounded))
}

internal class MissingFile(
    val state: RestoredChapterState,
    val key: String?,
    val edited: Boolean,
    private val label: ReleaseLabel?,
) {
    // A path can be reused while a file is absent. Require the original label and never
    // use a different key to settle an explicit local decision or an unlabelled old backup.
    fun accepts(input: ReleaseInput): Boolean {
        val incoming = input.info
        if (incoming.unsafe) return false
        if (incoming.key.isNotEmpty()) {
            if (edited || key == null || !generatedKey.matches(key) || !generatedKey.matches(incoming.key)) return false
        }
        // Pre-upgrade records lack a label and retain the legacy keyless restore path.
        if (label == null) return incoming.key.isEmpty()
        return label.name.isNotBlank() && label.name == input.name &&
            sameSourceNumber(label.sourceNumber, incoming.sourceNumber ?: input.number) &&
            label.groups.toSet() == input.groups.toSet() &&
            !incoming.contradicts(ReleaseInfo(volume = label.volume, number = label.number, language = label.language))
    }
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
    missing: Map<String, MissingFile>,
    removed: List<ChapterTombstone>,
    repairs: Map<String, StoredRelease>,
) {
    val disputed = mutableSetOf<String>()
    val rejected = mutableSetOf<String>()
    val rejectedUrls = mutableSetOf<String>()
    val held = missing.mapNotNull { (url, file) -> file.key?.let { it to url } }.toMap()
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
        val shifted by lazy(LazyThreadSafetyMode.NONE) {
            val unambiguous = disputed.isEmpty() && missing.isEmpty() && removed.isEmpty() &&
                foreignKeys.isEmpty() && claims.values.all { it == 1 } && activeClaims.size == inputs.size &&
                rows.size == active.size && active.size >= 2 && inputs.size >= 2 &&
                rows.none { it.info.editedLabel() } && inputs.none { input ->
                    val current = active[input.url]?.info
                    val key = input.info.key
                    input.info.editedLabel() || current?.contradicts(input.info) == true ||
                        (key.isNotEmpty() && !generatedKey.matches(key) && current?.key != key) ||
                        (current != null && input.info.differentKey(current.key) && !generatedKey.matches(current.key))
                }
            if (!unambiguous) {
                false
            } else {
                val device = rows.map { ChapterPosition(it.url, it.name, it.number) }
                val backup = inputs.map { ChapterPosition(it.url, it.name, it.number) }
                if (device.size > backup.size) positionsShifted(backup, device) else positionsShifted(device, backup)
            }
        }
        val relabelled by lazy(LazyThreadSafetyMode.NONE) { relabelledAddresses(active, activeClaims) }
        val candidates = inputs.mapIndexedNotNull { index, input ->
            val info = input.info
            val key = info.key
            val found = keyed[key]
            val repair = if (key.isEmpty() && !info.unsafe && info.unavailableAt == null) repairs[input.url] else null
            val current = repair ?: active[input.url]
            val retained = info.unavailableAt != null
            val target = found ?: current.takeUnless { retained }
            val file = missing[input.url]
            val blocked = when {
                key.isNotEmpty() && key.isBlank() -> true
                key in held && (retained || held[key] != input.url) -> true
                key in foreignKeys || (key.isNotEmpty() && claims[key] != 1) -> true
                !retained && input.url in collisions -> true
                found != null -> found.info.contradicts(info)
                retained -> key.isBlank()
                repair != null -> activeClaims[input.url]?.size != 1 || repair.url in activeClaims ||
                    repair.url in disputed || repair.info.contradicts(info) ||
                    !repair.name.trim().equals(input.name.trim(), ignoreCase = true) ||
                    !repair.canAdopt("", input.name, info.sourceNumber ?: input.number, false)
                // Inserting the wrong release would consume the missing file and make its
                // replacement's title evidence for the next restore.
                file != null && key.isEmpty() && (activeClaims[input.url]?.size != 1 || !file.accepts(input)) -> true
                file != null && info.differentKey(file.key) &&
                    (current != null || input.url in disputed || !file.accepts(input)) -> true
                input.url in disputed && (key.isBlank() || current != null) -> true
                current == null -> false
                current.info.contradicts(info) -> true
                else -> !current.canAdopt(
                    key,
                    input.name,
                    info.sourceNumber ?: input.number,
                    info.sourceNumber != null,
                ) && !shifted && input.url !in relabelled
            }
            if (blocked) {
                reject(input)
                null
            } else {
                Match(index, input, target)
            }
        }
        val doubleClaims = candidates.filterNot { it.retained }.groupBy { it.url }
            .filterValues { group ->
                // Legacy duplicates at one address can fold together. Different addresses
                // claiming the same repair could instead belong to separate releases.
                group.size > 1 && group.any {
                    it.input.info.key.isNotEmpty() || it.input.url != group.first().input.url
                }
            }.keys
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
        // A removed file and an active chapter must never introduce competing claims in one backup.
        val blocked = mutableSetOf<String>()
        if (removed.isNotEmpty()) {
            val counts = removed.mapNotNull { it.releaseKey }.groupingBy { it }.eachCount()
            val urls = removed.groupingBy { it.url }.eachCount()
            val historyKeys = activity.mapTo(hashSetOf()) { it.key }
            for (file in removed) {
                val url = file.url
                val key = file.releaseKey
                val current = active[url]
                val prior = missing[url]
                val localKey = current?.info?.key?.takeIf { it.isNotEmpty() } ?: prior?.key
                val edited = url in protected || prior?.edited == true
                val invalid = when {
                    urls[url] != 1 || url in activeClaims -> true
                    key == null -> edited && (file.flags.isNotEmpty() || file.coverage != null)
                    key in foreignKeys || key in claims || key in historyKeys || counts[key] != 1 -> true
                    key in keyed && keyed[key]?.url != url -> true
                    key in held && held[key] != url -> true
                    else -> (localKey != null || edited) && localKey != key
                }
                if (invalid) blocked += url
            }
        }
        selection = ReleaseSelection(
            selected,
            disputed,
            activity.mapTo(mutableSetOf()) { it.url },
            matches.filter { it.input.info.key.isEmpty() && it.url != it.input.url }
                .associate { it.input.url to it.url },
            protected,
            active,
            missing,
            removed,
            blocked,
        )

        // The active merge can change progress. Only decisions and retained copies need that new state.
        // An unknown history key can also depend on a number corrected during the merge.
        canReuseRows =
            removed.isEmpty() && matches.size == inputs.size && rows.none { it.info.decisions.isNotEmpty() } &&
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

// A full chapter list, unlike a history record, can distinguish a mid-list correction
// from a rolling latest link, a reset or a caption which moved to another address.
private fun relabelledAddresses(
    active: Map<String, StoredRelease>,
    claims: Map<String, List<ReleaseInput>>,
): Set<String> {
    val incoming = claims.values.mapNotNull { it.singleOrNull() }
    val previousMax = active.values.maxOfOrNull { it.info.sourceNumber ?: it.number } ?: return emptySet()
    val incomingMax = incoming.maxOfOrNull { it.info.sourceNumber ?: it.number } ?: return emptySet()
    val oldNames = active.values.groupingBy { it.name }.eachCount()
    val newNames = incoming.groupingBy { it.name }.eachCount()
    val result = mutableSetOf<String>()
    val renumbered = mutableSetOf<String>()
    for (input in incoming) {
        val prior = active[input.url] ?: continue
        if (prior.name == input.name || prior.info.editedLabel() || input.info.editedLabel()) continue
        if (!prior.number.isFinite() || !input.number.isFinite()) continue
        if (input.info.key.isNotEmpty() && !generatedKey.matches(input.info.key)) continue
        if (input.info.key.isNotEmpty() && prior.info.key.isNotEmpty() && !generatedKey.matches(prior.info.key)) {
            continue
        }
        if (prior.name.isNotBlank() && oldNames[prior.name] == 1 && newNames[prior.name] == 1) continue
        if (input.name.isNotBlank() && newNames[input.name] == 1 && oldNames[input.name] == 1) continue
        if (sameChapterAtAddress(prior.name, input.name)) {
            result += input.url
            continue
        }
        val old = WrittenLabel(prior.name)
        val new = WrittenLabel(input.name)
        if (old.volume != null && new.volume != null && old.volume != new.volume) continue
        if (installmentChanged(prior.name, input.name)) continue
        val from = old.number?.toDoubleOrNull() ?: continue
        val to = new.number?.toDoubleOrNull() ?: continue
        if (from == to || from > incomingMax || to > previousMax) continue
        renumbered += input.url
    }
    val changed = incoming.count { next ->
        active[next.url]?.let { !sameChapterAtAddress(it.name, next.name) } == true
    }
    if (changed <= 1 || changed <= minOf(active.size, incoming.size) / 2) result += renumbered
    return result
}

// Two devices can each back up the same pre-key library. Only locally minted keys can
// take this path, after ruling out former addresses, reuse, competing claims and conflicting facts.
private val generatedKey = Regex("r:[0-9a-f]{32}")

private fun StoredRelease.canAdopt(
    key: String,
    otherName: String,
    otherNumber: Double,
    corrected: Boolean,
): Boolean {
    if (key.isNotEmpty() && info.key.isNotEmpty() && (!generatedKey.matches(info.key) || !generatedKey.matches(key))) {
        return false
    }
    val source = info.sourceNumber ?: number
    if (!source.isFinite() || !otherNumber.isFinite()) return false
    // A legacy or locally generated key can describe the same caption at an inferred fractional position.
    // Foreign keys still require corroboration from the source number.
    if (!sameSourceNumber(source, otherNumber) && !corrected && info.sourceNumber == null &&
        (
            name != otherName || (
                key.isNotEmpty() && !generatedKey.matches(key) &&
                    (source % 1.0 != 0.0 || otherNumber % 1.0 != 0.0)
                )
            )
    ) {
        return false
    }
    return sameChapterAtAddress(name, otherName)
}

private fun StoredRelease.acceptsActivity(key: String, label: ReleaseLabel?, known: Boolean): Boolean {
    if (label == null) return known || info.key.isEmpty()
    if (info.contradicts(ReleaseInfo(volume = label.volume, number = label.number, language = label.language))) {
        return false
    }
    return known || canAdopt(key, label.name, label.sourceNumber, label.corrected)
}

private fun ReleaseInfo.editedLabel() = sourceNumber != null || copyMark != null ||
    decisions.any { it.field == "number" || it.field == "copy" || it.field == "coverage" }

private fun ReleaseInfo.differentKey(local: String?) = !local.isNullOrEmpty() && key.isNotEmpty() && key != local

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
    removed: List<ChapterTombstone> = emptyList(),
    restoreActive: suspend (ReleaseSelection) -> T,
): T = database.transactionWithResult {
    val queries = database.release_referenceQueries
    queries.beginRestore()
    val stored = rows(type, listOf(owner))
    val missing = database.chapter_tombstoneQueries.run {
        fun unstamped(
            url: String,
            read: Long,
            mark: Long,
            progress: Long,
            reading: String?,
            bookmark: String?,
            key: String?,
            coverage: String?,
            name: String?,
            number: Double?,
            volume: String?,
            exact: String?,
            language: String?,
            credit: String?,
        ): Pair<String, MissingFile> {
            val state = RestoredChapterState(
                read = reading == null && read != 0L,
                bookmark = bookmark == null && mark != 0L,
                progress = if (reading == null) progress else 0L,
            )
            val label = if (name != null && number != null && credit != null) {
                ReleaseLabel(name, number, volume, exact, language, JsonStringListColumnAdapter.decode(credit))
            } else {
                null
            }
            val edited = reading != null || bookmark != null || coverage != null
            return url to MissingFile(state, key, edited, label)
        }
        when (type) {
            StoredType.MANGA -> unstampedMangaActivity(owner, ::unstamped)
            StoredType.NOVELS -> unstampedNovelActivity(owner, ::unstamped)
        }.awaitAsList().toMap()
    }
    val keys = (inputs.map { it.info.key } + activity.map { it.key }).filterTo(mutableSetOf()) { it.isNotBlank() }
    removed.mapNotNullTo(keys) { it.releaseKey }
    keys.removeAll(stored.map { it.info.key }.toSet())
    keys.removeAll(missing.values.mapNotNull { it.key }.toSet())
    val foreign = readInChunks(keys) {
        when (type) {
            StoredType.MANGA -> queries.claimedMangaKeys(it)
            StoredType.NOVELS -> queries.claimedNovelKeys(it)
        }.awaitAsList()
    }.toSet()
    val repairs = if (stored.any { it.info.aliases.isNotEmpty() } && inputs.any { it.info.key.isEmpty() }) {
        val ledger = ReleaseLedger(database)
        val moves = ledger.repairHistory(type, owner, ledger.rows(type, owner))
        val occupied = stored.mapTo(hashSetOf()) { it.url }
        occupied += activity.map { it.url }
        occupied += missing.keys
        occupied += removed.map { it.url }
        val aliases = stored.flatMap { it.info.aliases }.groupingBy { it }.eachCount()
        buildMap {
            for (row in stored) {
                if (row.info.unavailableAt != null) continue
                val verified = moves[row.id] ?: continue
                for (old in row.info.aliases) {
                    if (old in verified && old !in occupied && aliases[old] == 1) put(old, row)
                }
            }
        }
    } else {
        emptyMap()
    }
    val ownership = Ownership(stored, inputs, foreign, activity, missing, removed, repairs)
    val retainedIds = ownership.matches.filter { it.retained && it.device == null }.associate {
        it.index to insertRetained(it.index, checkNotNull(it.input.info.unavailableAt))
    }
    val result = restoreActive(ownership.selection)
    val updated = if (ownership.canReuseRows) stored else rows(type, listOf(owner))
    val byId = updated.associateBy { it.id }
    val byUrl = updated.filter { it.info.unavailableAt == null }.associateBy { it.url }
    val byKey = updated.filter { it.info.key.isNotEmpty() }.associateBy { it.info.key }.toMutableMap()
    val compare = ownership.matches.mapNotNull { match ->
        val prior = match.device ?: return@mapNotNull null
        prior.id.takeIf {
            prior.info.decisions.isNotEmpty() && match.input.info.decisions.isNotEmpty() &&
                match.input.info.differentKey(prior.info.key)
        }
    }
    val imports = readInChunks(compare) { ids ->
        fun proof(id: Long, field: String, key: String) = (id to field) to key
        when (type) {
            StoredType.MANGA -> queries.mangaImports(ids, ::proof)
            StoredType.NOVELS -> queries.novelImports(ids, ::proof)
        }.awaitAsList()
    }.toMap()
    val writer = ReleaseWriter(database, type, owner, imports)
    val claimed = mutableSetOf<Long>()
    val bindings = mutableMapOf<Long, String>()
    // A new upload can reuse the old link with a fresh file key. Two existing URLs
    // pointing at each other, on the other hand, do not authorize a swap.
    val separateFiles by lazy(LazyThreadSafetyMode.NONE) {
        ownership.matches.mapNotNullTo(hashSetOf()) { match ->
            match.url.takeIf { generatedKey.matches(match.input.info.fileAddress.orEmpty()) }
        }
    }
    ownership.matches.forEach { match ->
        val id = match.device?.id ?: retainedIds[match.index]
        val row = if (id == null) byUrl[match.url] else byId[id]
        if (row != null) {
            val info = match.input.info
            claimed += row.id
            if (match.device == null && info.differentKey(row.info.key) && missing[row.url]?.key != row.info.key) {
                ownership.rejected += info.key
                ownership.conflicts++
                return@forEach
            }
            if (info.key.isNotEmpty()) byKey[info.key] = row
            val saved = missing[row.url]?.state?.takeIf { !match.retained && ownership.selection.safe(row.url) }
            writer.merge(match, row, saved)
            val address = info.fileAddress
            if (address != null && (match.device == null || address != (row.info.fileAddress ?: row.url))) {
                val holder = byUrl[address]
                val available = match.device == null || (
                    row.info.fileAddress == null && row.url == match.input.url && match.input.noLocalFiles &&
                        (holder == null || holder.info.fileAddress != null || address in separateFiles) &&
                        !database.release_lifecycleQueries.hasReleaseTranslation(
                            type.toDbValue(),
                            owner,
                            row.url,
                        ).awaitAsOne() &&
                        !database.translationQueries.chapterSegments(type.toDbValue(), owner, row.id, "")
                            .execute { it.next() }.await()
                    )
                if (available && info.key.isNotBlank() && address.isNotBlank() &&
                    (address == row.url || address in info.aliases || generatedKey.matches(address))
                ) {
                    bindings[row.id] = address
                } else {
                    ownership.conflicts++
                }
            }
        }
    }
    if (bindings.isNotEmpty()) ownership.conflicts += writer.restoreBindings(updated, bindings)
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
                (known == null && record.key in ownership.held) ||
                !row.acceptsActivity(record.key, record.label, known != null)
            ) {
                if (record.key !in ownership.rejected) ownership.conflicts++
            } else {
                if (known == null && row.canTakeKey) writer.putKey(row.id, record.key)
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

// Adopting the backup key on a locally edited row would make unrelated revisions comparable on replay.
private val StoredRelease.canTakeKey get() = info.key.isEmpty() && info.decisions.isEmpty()

private class ReleaseWriter(
    val db: Database,
    type: StoredType,
    val owner: Long,
    private val imports: Map<Pair<Long, String>, String>,
) {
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

    // Resolve the entire set before writing, since a
    // moved release can still own the URL of another upload with a separate generated file key.
    suspend fun restoreBindings(rows: List<StoredRelease>, bindings: Map<Long, String>): Int {
        val duplicates = bindings.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        val wanted = bindings.filterValues { it !in duplicates }.entries.associate { it.value to it.key }
        val original = rows.associate { it.id to (it.info.fileAddress ?: it.url) }
        val taken = original.filterKeys { it !in bindings || bindings.getValue(it) in duplicates }.values.toMutableSet()
        // If a claim is blocked, its current file stays reserved too.
        val pending = ArrayDeque(taken)
        while (pending.isNotEmpty()) {
            val id = wanted[pending.removeFirst()] ?: continue
            val address = original.getValue(id)
            if (taken.add(address)) pending.addLast(address)
        }
        val queries = db.translation_file_bindingQueries
        var skipped = bindings.size
        for ((address, id) in wanted) {
            if (address in taken) continue
            if (manga) {
                queries.restoreMangaBinding(id, owner, address)
            } else {
                queries.restoreNovelBinding(id, owner, address)
            }
            skipped--
        }
        return skipped
    }

    suspend fun alias(id: Long, url: String) {
        if (manga) q.putMangaAlias(id, url) else q.putNovelAlias(id, url)
    }

    suspend fun protectUnlisted(prior: StoredRelease, row: StoredRelease) {
        if (row.state == prior.state) return
        var state = row.state
        for (edit in prior.info.decisions) {
            // Settlement may have advanced this field independently of the other flag.
            if (edit !in row.info.decisions) continue
            when (edit.field) {
                "read" -> state = state.copy(
                    read = prior.state.read,
                    progress = maxOf(prior.state.progress, row.state.progress),
                )
                "bookmark" -> state = state.copy(bookmark = prior.state.bookmark)
            }
        }
        updateState(row, state)
    }

    suspend fun merge(match: Match, row: StoredRelease, saved: RestoredChapterState?) {
        val id = row.id
        val incoming = match.input.info
        val local = match.device?.info
        if (incoming.key.isNotEmpty() && row.canTakeKey && local?.decisions.isNullOrEmpty()) {
            putKey(id, incoming.key)
        }
        val volume = local?.volume ?: incoming.volume
        val exact = local?.number ?: incoming.number
        val language = local?.language ?: incoming.language
        var source = if (match.retained) local?.sourceNumber else null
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
        // Restoring a local file can settle newer decisions after the initial snapshot.
        row.info.decisions.filter { it.field in setOf("coverage", "read", "bookmark") }.forEach { edits[it.field] = it }
        // A newly inserted row may already have inherited a different release's decisions.
        val sameRelease = incoming.key.isNotEmpty() && row.info.key == incoming.key
        for ((field, choices) in incoming.decisions.groupBy { it.field }) {
            val edit = choices.singleOrNull()
            if (edit == null || !edit.valid(match.input)) {
                conflicts++
                continue
            }
            val prior = edits[field]
            if (prior == null && (field == "number" || field == "copy") &&
                saved != null && row.unorderedConflict(edit)
            ) {
                conflicts++
                continue
            }
            val ordered = prior?.origin == edit.origin && (sameRelease || imports[id to field] == incoming.key)
            if (prior != null && (!ordered || prior.revision >= edit.revision)) {
                if (!ordered || prior.revision == edit.revision) {
                    if (prior.value != edit.value || prior.cleared != edit.cleared) conflicts++
                }
                continue
            }
            if (prior == null && (old?.unorderedConflict(edit) == true || saved?.rejectsReset(edit) == true)) {
                conflicts++
                continue
            }
            val reset = if (edit.cleared) 1L else 0L
            if (manga) {
                q.putMangaDecision(id, field, reset, edit.value, edit.origin, edit.revision)
            } else {
                q.putNovelDecision(id, field, reset, edit.value, edit.origin, edit.revision)
            }
            if (incoming.differentKey(row.info.key)) {
                if (manga) {
                    q.putMangaImport(id, field, row.info.key, incoming.key, edit.origin, edit.revision)
                } else {
                    q.putNovelImport(id, field, row.info.key, incoming.key, edit.origin, edit.revision)
                }
            }
            edits[field] = edit
            if (!match.retained) project(edit, row, old, incoming)
        }
        if (match.retained) {
            val edit = edits["number"]
            if (edit != null) {
                val original = local?.sourceNumber ?: old?.number ?: incoming.sourceNumber ?: row.number
                source = original.takeUnless { edit.cleared }
                val number = if (edit.cleared) original else checkNotNull(edit.value).toDouble()
                if (number != row.number) updateNumber(id, number)
            } else if (source == null && incoming.sourceNumber?.isFinite() == true &&
                match.input.number.isFinite() && incoming.decisions.none { it.field == "number" }
            ) {
                // A legacy backup has no decision. Keep its correction and reset value together.
                source = incoming.sourceNumber
                if (match.input.number != row.number) updateNumber(id, match.input.number)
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
            val savedProgress = when {
                old != null && reading in old.info.decisions -> old.state.progress
                reading in row.info.decisions -> row.state.progress
                else -> null
            }
            val progress = when {
                read -> state.progress
                savedProgress == null -> match.input.state.progress
                (sameRelease || imports[id to "read"] == incoming.key) &&
                    incoming.decisions.singleOrNull { it.field == "read" } == reading &&
                    reading.valid(match.input) ->
                    maxOf(savedProgress, match.input.state.progress)
                else -> savedProgress
            }
            state = state.copy(read = read, progress = progress)
        }
        edits["bookmark"]?.let { state = state.copy(bookmark = it.value == "1") }
        updateState(row, state)
        if (manga && match.retained && match.device != null && match.input.pageCount > 0) {
            q.keepMangaPageCount(match.input.pageCount, id)
        }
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

private fun RestoredChapterState.rejectsReset(edit: ReleaseDecision) = edit.value == "0" && when (edit.field) {
    "read" -> read || progress > 0L
    "bookmark" -> bookmark
    else -> false
}

private fun StoredRelease.unorderedConflict(edit: ReleaseDecision) = when (edit.field) {
    "read", "bookmark" -> state.rejectsReset(edit)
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
