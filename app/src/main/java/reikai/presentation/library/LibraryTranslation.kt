package reikai.presentation.library

import reikai.domain.entry.EntryId
import reikai.translate.Billing
import reikai.translate.Payees

/** How many of the selection's chapters are downloaded and how many are not, for the Translate dialog. */
data class TranslateCounts(val downloaded: Int, val notDownloaded: Int)

/**
 * Translating the chapters of the selected series from the library, for a content type whose chapters are text.
 * Each verb takes the entries to act on and expands a merged series to its members itself.
 */
interface LibraryTranslation {
    /** What bills for what it translates now, null for a free engine or none. */
    val billing: Billing?

    /** Whether translation is switched on; while off nothing here is offered, not even deleting. */
    val isOn: Boolean

    /** Whether an engine is set up, without which only deleting translations is offered. */
    val translates: Boolean

    suspend fun counts(entries: Set<EntryId>): TranslateCounts

    /**
     * Queues [entries]' downloaded chapters, or every chapter with [all], agreeing to pay the engine the dialog named
     * ([agreed], null when none), which alone may charge for them.
     */
    fun translate(entries: Set<EntryId>, all: Boolean, agreed: Payees?, onQueued: (Int) -> Unit)

    /** Deletes every translation [entries]' chapters have, calling [onFailed] when a file could not be deleted. */
    fun deleteTranslations(entries: Set<EntryId>, onFailed: () -> Unit)
}
