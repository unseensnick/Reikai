package reikai.novel.export

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import coil3.asDrawable
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.size.Size
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.util.system.getBitmapOrNull
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.workManager
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import reikai.data.export.ExportWork
import reikai.data.local.EPUB
import reikai.data.notification.hiddenEntryIds
import reikai.data.novel.NovelStatusCode
import reikai.domain.entry.EntryId
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.library.bookLanguage
import reikai.domain.library.entryLanguage
import reikai.domain.manga.AdultContentChecker
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.local.LocalNovelLanguageRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.asNovelCover
import reikai.domain.novel.model.withCustomInfo
import reikai.domain.novel.ownersOf
import reikai.novel.download.NovelDownloadedTexts
import reikai.novel.local.LocalNovelSource
import reikai.novel.local.epub.EpubBook
import reikai.novel.network.NovelImageRequests
import reikai.novel.source.NovelSourceManager
import reikai.storage.deleteUnwritten
import reikai.translate.ChapterTranslationService
import reikai.translate.Consent
import reikai.translate.ExportRun
import reikai.translate.NovelChapterTranslation
import reikai.translate.Payees
import reikai.translate.PreparedChapters
import reikai.translate.Tap
import reikai.translate.TapAsk
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.IOException
import java.io.OutputStream

/**
 * Writes novels as EPUB files: the chapters on the device (downloaded, or a local novel's own) in reading
 * order, with the novel's details and cover. One novel goes to the file the user named; several go into the
 * folder they picked, a file each. Foreground, since a long novel takes a while and must not die with the app.
 */
class NovelEpubExportWorker(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val graph: AppGraph = context.metroGraph()

    init {
        graph.inject(this)
    }

    @Inject private lateinit var novelRepository: NovelRepository

    @Inject private lateinit var downloadedTexts: NovelDownloadedTexts

    @Inject private lateinit var sourceManager: NovelSourceManager

    @Inject private lateinit var localNovelLanguages: LocalNovelLanguageRepository

    @Inject private lateinit var imageRequests: NovelImageRequests

    @Inject private lateinit var getEntryCustomInfo: GetEntryCustomInfo

    @Inject private lateinit var securityPreferences: SecurityPreferences

    @Inject private lateinit var adultChecker: AdultContentChecker

    @Inject private lateinit var preparedChapters: PreparedChapters

    @Inject private lateinit var translation: ChapterTranslationService

    private val mode by lazy {
        EpubTextMode.entries.getOrElse(inputData.getInt(KEY_MODE, 0)) { EpubTextMode.ORIGINAL }
    }

    // One tap for every book, so an answer nothing could keep is the last one paid for. A run the system started again
    // carries on under it, so it asks again for nothing already paid for to no use
    private val ask by lazy {
        inputData.getString(KEY_ASKED)?.let { TapAsk(Payees(it), Tap(onChapter = runAttemptCount == 0)) }
    }

    // A book cut short is deleted where it is written, so a cancel leaves no unreadable file behind
    private val progress by lazy { ExportWork.EPUB.progress(context, id) }

    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        ExportWork.EPUB.progressId,
        progress.build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    override suspend fun doWork(): Result = ExportWork.EPUB.run(context, this, ::exportAll)

    private suspend fun exportAll(ids: List<Long>): Result {
        val target = inputData.getString(KEY_TARGET)?.let(Uri::parse) ?: return Result.failure()
        val toFolder = inputData.getBoolean(KEY_TO_FOLDER, false)
        val writer = EpubWriter(includePictures = inputData.getBoolean(KEY_PICTURES, true))
        val run = inputData.getLong(KEY_FIRST_ID, NO_RUN).takeIf { it != NO_RUN }
            ?.let { EpubRun(inputData.getInt(KEY_FROM, 1), it, inputData.getLong(KEY_LAST_ID, it)) }

        // As the library shows them, so the book carries what the user put in Edit info.
        val novels = ids.mapNotNull { novelRepository.getById(it) }
            .map { it.withCustomInfo(getEntryCustomInfo.await(EntryId.Novel(it.id))) }
        val hidden = hiddenEntryIds(
            novels,
            securityPreferences.hideNotificationContent.get(),
            securityPreferences.hideAdultNotificationContent.get(),
            Novel::id,
            adultChecker::adultNovelIdsAmong,
        )
        val books = ExportRun(context.stringResource(MR.strings.export_epub_text_translated), EPUB)
        var written = 0
        val failed = LinkedHashMap<Novel, Throwable?>()
        for (novel in novels) {
            val shownTitle = if (novel.id in hidden) {
                context.stringResource(MR.strings.export_epub_running)
            } else {
                context.stringResource(MR.strings.export_epub_progress, novel.title)
            }
            val fileName = books.fileName(novel.title, mode).takeIf { toFolder }
            val outcome = runCatchingCancellable { export(novel, target, fileName, writer, run, shownTitle, books) }
                .onFailure { logcat(LogPriority.ERROR, it) { "Could not export novel ${novel.id}" } }
            if (outcome.getOrDefault(false)) written++ else failed[novel] = outcome.exceptionOrNull()
        }
        // The file the picker made for a book that was never written, by the rule a declined export's goes by
        val pickedSince = inputData.getLong(KEY_PICKED_SINCE, 0)
        if (written == 0 && !toFolder && pickedSince > 0) {
            val _ = deleteUnwritten(context, target, pickedSince)
        }
        ExportWork.EPUB.notifyResult(
            context,
            when {
                failed.isEmpty() -> context.pluralStringResource(MR.plurals.export_epub_done, written, written)
                failed.keys.any { it.id in hidden } ->
                    context.pluralStringResource(MR.plurals.export_epub_failed_count, failed.size, failed.size)
                else -> context.stringResource(
                    MR.strings.export_epub_failed,
                    failed.entries.joinToString {
                        failedName(it.key.title, it.value)
                    },
                )
            },
            ExportWork.untranslatedLine(context, books),
        )
        return if (written > 0 || failed.isEmpty()) Result.success() else Result.failure()
    }

    /**
     * False when [novel] has no chapter on the device to put in a book. [fileName] names the book in the folder
     * [target]; null writes the file [target] itself. [shownTitle] is what the progress notice may say.
     */
    private suspend fun export(
        novel: Novel,
        target: Uri,
        fileName: String?,
        writer: EpubWriter,
        run: EpubRun?,
        shownTitle: String,
        books: ExportRun,
    ): Boolean {
        val onDevice = downloadedTexts.chaptersOf(novel.id, sourceScoped = false).onDisk
        val chosen = run?.let { chaptersInRun(onDevice, it) { chapter -> chapter.id } } ?: onDevice
        if (chosen.isEmpty()) return false
        val owners = novelRepository.ownersOf(chosen)
        // Pinned as the export begins, so the book's language and every chapter in it agree
        val pinnedTarget = translation.targetLanguage()
        // Filled as chapters are translated, read once they are all written
        val texts = TranslatedExport(withOriginals = mode == EpubTextMode.BOTH)
        val book = EpubExportBook(
            title = novel.title,
            author = novel.author,
            description = novel.description,
            // A local novel's own language, else its source's; a local source's own is a placeholder.
            language = if (mode == EpubTextMode.ORIGINAL) {
                bookLanguage(
                    entryLanguage(
                        LocalNovelSource.isLocal(novel.source),
                        localNovelLanguages.get(novel.url),
                        sourceManager.langOf(novel.source),
                    ),
                )
            } else {
                pinnedTarget
            },
            genres = novel.genre.orEmpty(),
            identifier = "${EpubBook.REIKAI_IDENTIFIER_PREFIX}novel:${novel.source}:${novel.url}",
            cover = cover(novel),
            artist = novel.artist,
            status = NovelStatusCode.toSourceString(novel.status.toInt()),
            // A run is one volume of the novel, placed by its first chapter so several runs import in order.
            seriesPosition = run?.position,
            translatedBy = { texts.credits.translators },
            chapters = chosen.map { chapter ->
                val sourceId = owners[chapter.novelId]?.source
                ExportChapter(chapter.url, { imageRequests.localPicture(it, sourceId) }) {
                    // Read once: a translation prepared from this copy never fetches the chapter if it goes meanwhile
                    val raw = storedOrNamed(chapter.name) { downloadedTexts.storedText(chapter, owners) }
                    val stored = downloadedTexts.htmlOf(raw, chapter)
                    if (mode == EpubTextMode.ORIGINAL) {
                        ExportText(stored, chapter.name)
                    } else {
                        texts.text(chapter.name, stored, translated(chapter, raw, pinnedTarget), pinnedTarget)
                    }
                }
            },
        )
        val write: suspend (OutputStream) -> Unit = { out ->
            writer.write(book, out) { done ->
                progress.setContentTitle(shownTitle).setProgress(chosen.size, done, false)
                context.notify(ExportWork.EPUB.progressId, progress.build())
            }
        }
        if (fileName != null) {
            val folder = UniFile.fromUri(context, target) ?: throw IOException("No folder")
            folder.writeBookNamed(context, fileName, write)
        } else {
            // A file the picker named, which the reader chose to create or to replace.
            (UniFile.fromUri(context, target) ?: throw IOException("No file")).writeBookOver(context, write)
        }
        // Counted once the book is written, so a book that failed, which the notice names, adds none
        books.written(texts.untranslated, texts.partly)
        return true
    }

    /**
     * [chapter] translated as the reader translates it, joining its chapter's job so an export and the queue never pay
     * twice. Exported chapters are translated in order, for names to be learned.
     */
    private suspend fun translated(
        chapter: NovelChapter,
        raw: String,
        target: String,
    ): NovelChapterTranslation.Translation {
        val prepared = preparedChapters.of(chapter, raw)
        // Read per chapter, since an engine switched to a paid one mid-export must not pay for the rest
        val consent = Consent.ofExport(ask, translation.payeesNow)
        return translation.translateInto(target, chapter, prepared, consent) { !isStopped }
    }

    /** Loaded as the library draws it, so a custom cover, a local series' own file and a cached one all count. */
    private suspend fun cover(novel: Novel): ExportPicture? {
        val request = ImageRequest.Builder(context)
            .data(novel.asNovelCover())
            .size(Size.ORIGINAL)
            .allowHardware(false)
            .build()
        return context.imageLoader.execute(request).image
            ?.asDrawable(context.resources)
            ?.getBitmapOrNull()
            ?.let(::coverPicture)
    }

    companion object {
        private const val KEY_TARGET = "target"
        private const val KEY_TO_FOLDER = "to_folder"
        private const val KEY_PICTURES = "pictures"
        private const val KEY_FROM = "from"
        private const val KEY_FIRST_ID = "first_id"
        private const val KEY_LAST_ID = "last_id"
        private const val KEY_MODE = "mode"
        private const val KEY_ASKED = "asked"
        private const val KEY_PICKED_SINCE = "picked_since"
        private const val NO_RUN = -1L

        /**
         * Exports [novelIds] to [target]: a file for one novel, a folder ([toFolder]) for several. [run] picks a run of
         * the chapters on the device, null exporting them all. [asked] is the billing engine the user said yes to, and
         * [pickedSince] when the picker that made a file [target] opened.
         */
        fun start(
            context: Context,
            novelIds: List<Long>,
            target: Uri,
            toFolder: Boolean,
            includePictures: Boolean,
            run: EpubRun? = null,
            mode: EpubTextMode = EpubTextMode.ORIGINAL,
            asked: String? = null,
            pickedSince: Long = 0,
        ) {
            val request = OneTimeWorkRequestBuilder<NovelEpubExportWorker>()
                // An export queued behind another goes foreground only when its turn comes, often from the
                // background, which Android refuses a plain worker.
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(
                    workDataOf(
                        KEY_TARGET to target.toString(),
                        KEY_TO_FOLDER to toFolder,
                        KEY_PICTURES to includePictures,
                        KEY_FROM to (run?.position ?: 0),
                        KEY_FIRST_ID to (run?.firstId ?: NO_RUN),
                        KEY_LAST_ID to (run?.lastId ?: NO_RUN),
                        KEY_MODE to mode.ordinal,
                        KEY_ASKED to asked,
                        KEY_PICKED_SINCE to pickedSince,
                    ),
                )
                .build()
            // On the app scope, since the ids are written to disk first and the caller is on Main.
            context.appGraph.appCoroutineScope.launchIO {
                val queued = ExportWork.EPUB.queue(context, request.id, novelIds) {
                    context.workManager.enqueue(request).await()
                }
                // The library already cleared its selection, so this notice is all that says the export never began.
                if (!queued) {
                    ExportWork.EPUB.notifyResult(
                        context,
                        context.pluralStringResource(MR.plurals.export_epub_failed_count, novelIds.size, novelIds.size),
                    )
                }
            }
        }
    }
}

/**
 * A run of a novel's chapters on the device for one book. [position] is where the pick started, the book's place
 * in its series; [firstId] and [lastId] name its ends, so a chapter downloaded or deleted before the export runs
 * cannot shift which ones it holds, as positions did.
 */
data class EpubRun(val position: Int, val firstId: Long, val lastId: Long)

/** A chapter whose text on the device is gone or cannot be read, so its book cannot be written whole. */
private class UnreadChapterException(val chapter: String, cause: Throwable? = null) :
    IOException("Could not read a chapter on the device", cause)

/** What [read] finds on the device for the chapter named [chapter], a failure or nothing there naming it. */
internal suspend fun storedOrNamed(chapter: String, read: suspend () -> String?): String =
    runCatchingCancellable { read() }.getOrElse { throw UnreadChapterException(chapter, it) }
        ?: throw UnreadChapterException(chapter)

/** The book named [title] as the notice names it once [error] stopped it, with the chapter to look at where one did. */
internal fun failedName(title: String, error: Throwable?): String =
    if (error is UnreadChapterException) "$title (${error.chapter})" else title

/** [chapters] from [run]'s first to its last, or none once either is off the device. */
internal fun <T> chaptersInRun(chapters: List<T>, run: EpubRun, id: (T) -> Long): List<T> {
    val first = chapters.indexOfFirst { id(it) == run.firstId }
    val last = chapters.indexOfFirst { id(it) == run.lastId }
    return if (first < 0 || last < first) emptyList() else chapters.subList(first, last + 1)
}
