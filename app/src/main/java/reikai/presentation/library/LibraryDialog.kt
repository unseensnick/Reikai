package reikai.presentation.library

import reikai.data.local.CombinableSeries
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.novel.translate.Billing
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.domain.category.model.Category

/**
 * The library dialogs, built by [LibraryEngine] rather than by either content type's model, because
 * anything derived from the selection must be derived where the selection lives: a combined list holds
 * both types, and two independently computed change-categories preselections cannot be merged after the
 * fact, only recomputed over the union. [ChangeCategory] and [Delete] carry the entries they act on
 * rather than reading the live selection at confirm time, since both dialog composables dismiss before
 * they confirm, so the dialog is already gone by the time the confirm runs.
 */
sealed interface LibraryDialog {

    /** [initialSelection] is already ordered and filtered; the dialog renders it as given. */
    data class ChangeCategory(
        val entries: Set<EntryId>,
        val initialSelection: List<CheckboxState<Category>>,
    ) : LibraryDialog

    /**
     * [groupedSourceCount] is the number of grouped sources behind the selection (0 = nothing merged, so
     * no extra option). [containsLocal] hides the delete-downloads option, which a local entry has no use
     * for, of either type.
     */
    data class Delete(
        val entries: Set<EntryId>,
        val groupedSourceCount: Int,
        val containsLocal: Boolean,
        /** Whether the selection holds a type whose chapters translate, which adds Translated chapters. */
        val offersTranslations: Boolean = false,
    ) : LibraryDialog

    /** The Translate confirm: what the selection would queue, and the engine that bills for it, if one does. */
    data class Translate(
        val entries: Set<EntryId>,
        val counts: TranslateCounts,
        val billing: Billing?,
    ) : LibraryDialog

    /**
     * [contentType] picks which view's settings the one shared sheet describes (its filter axes, its
     * category list, its Local badge), keyed on the dialog rather than on the ambient chip.
     *
     * A null [categoryId] is the global-sort scope, not a stale active category.
     */
    data class Settings(
        val contentType: ContentType,
        val categoryId: Long?,
        val initialTab: LibrarySettingsTab,
    ) : LibraryDialog

    /**
     * Combine as volumes over [series], the selection's local series, one of which the user keeps; [canOrganize]
     * where the storage can move their files, which offers Also organize files.
     */
    data class CombineVolumes(
        val type: StoredType,
        val entries: Set<EntryId>,
        val series: List<CombinableSeries>,
        val canOrganize: Boolean,
    ) : LibraryDialog
}
