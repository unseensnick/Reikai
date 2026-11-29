package reikai.data.backup

import android.content.Context
import android.net.Uri
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.BackupProtoReader
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupFields
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import kotlinx.serialization.protobuf.ProtoBuf
import reikai.domain.backup.RestorePreviewKeys
import reikai.domain.category.CategoryContentType
import tachiyomi.core.common.util.lang.withIOContext

/** What restoring a backup would bring onto this device, counted before anything is written. */
data class RestorePreview(val newEntries: Int, val entriesOnDevice: Int, val newCategories: Int)

/**
 * Counts a backup's series by the source and address a restore matches them by, both content types, and
 * its categories by the rules the restore adds them by, so the counts are what the restore will do.
 */
@Inject
class RestorePreviewReader(
    private val context: Context,
    private val parser: ProtoBuf,
    private val onDevice: RestorePreviewKeys,
    private val categoriesRestorer: CategoriesRestorer,
    private val novelRestorer: NovelRestorer,
) {
    suspend fun preview(uri: Uri): RestorePreview = withIOContext {
        val manga = HashMap<Long, MutableSet<String>>()
        val novels = HashMap<String, MutableSet<String>>()
        val categories = mutableListOf<BackupCategory>()
        val novelCategories = mutableListOf<BackupNovelCategory>()
        BackupProtoReader(context).read(uri) { field, data ->
            when (field) {
                // A fork's merged row is left out of a restore, so it is not counted either.
                BackupFields.MANGA -> parser.scannedManga(data).takeIf { it.source != FOREIGN_MERGED_SOURCE_ID }
                    ?.let { manga.getOrPut(it.source, ::HashSet).add(it.url) }
                BackupFields.NOVELS -> parser.scannedNovel(data).let {
                    novels.getOrPut(it.source, ::HashSet).add(it.url)
                }
                BackupFields.CATEGORIES ->
                    categories += parser.decodeFromByteArray(BackupCategory.serializer(), data)
                BackupFields.NOVEL_CATEGORIES ->
                    novelCategories += parser.decodeFromByteArray(BackupNovelCategory.serializer(), data)
            }
        }
        val entries = manga.values.sumOf { it.size } + novels.values.sumOf { it.size }
        val existing = manga.entries.sumOf { (source, urls) -> onDevice.mangaOnDevice(source, urls) } +
            novels.entries.sumOf { (source, urls) -> onDevice.novelsOnDevice(source, urls) }
        val newManga = categoriesRestorer.newCategories(categories)
        // A backup lists a universal category with both libraries' categories, and the manga half's restore adds
        // it first, so the novel half's then finds it already there.
        val universal = newManga.filter { it.contentType == CategoryContentType.UNIVERSAL }.mapTo(HashSet()) { it.name }
        RestorePreview(
            newEntries = entries - existing,
            entriesOnDevice = existing,
            newCategories = newManga.size + novelRestorer.newCategories(novelCategories).count {
                it.name !in universal
            },
        )
    }
}
