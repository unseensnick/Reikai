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
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.getBitmapOrNull
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import mihon.core.migration.Migrator
import reikai.data.notification.hiddenEntryIds
import reikai.data.novel.NovelStatusCode
import reikai.data.work.runIsOver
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
import reikai.translate.ChapterTranslationService
import reikai.translate.Consent
import reikai.translate.GlossarySwap
import reikai.translate.Payees
import reikai.translate.PreparedChapters
import reikai.translate.TranslationSegments
import reikai.translate.TranslationStatus
import reikai.translate.creditedEngines
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import mihon.icons.materialsymbols.R as MaterialSymbolsR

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

    // Chapters a translated export put in as their original, which the finished notice counts
    private var untranslated = 0

    private val exportIds = EpubExportIds(context)

    // WorkManager's own cancel intent for this run, so the notification action needs no receiver. A book
    // cut short is deleted where it is written, so a cancel leaves no unreadable file behind.
    private val progress by lazy {
        context.notificationBuilder(Notifications.CHANNEL_COMMON) {
            setSmallIcon(MaterialSymbolsR.drawable.rounded_book)
            setOngoing(true)
            setOnlyAlertOnce(true)
            addAction(
                MaterialSymbolsR.drawable.rounded_close,
                context.stringResource(MR.strings.action_cancel),
                context.workManager.createCancelPendingIntent(id),
            )
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        Notifications.ID_EPUB_EXPORT_PROGRESS,
        progress.build(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )

    override suspend fun doWork(): Result {
        val _ = Migrator.await()
        // One export at a time, each its own work: a WorkManager chain would cancel or fail every export
        // queued behind one the user cancelled or that failed, and the shared progress notice holds one run.
        return exportLock.withLock {
            setForegroundSafely()
            // WorkManager clears the progress only with a foreground service it started; a refused start leaves it.
            try {
                exportAll()
            } finally {
                context.cancelNotification(Notifications.ID_EPUB_EXPORT_PROGRESS)
                // Not suspended, so a cancel still deletes; doWork is off Main already.
                if (runIsOver()) exportIds.delete(id)
            }
        }
    }

    private suspend fun exportAll(): Result {
        val ids = withIOContext { exportIds.read(id) }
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
        val names = EpubFileNames()
        val translatedWord = context.stringResource(MR.strings.export_epub_text_translated)
        var written = 0
        val failed = mutableListOf<Novel>()
        for (novel in novels) {
            val shownTitle = if (novel.id in hidden) {
                context.stringResource(MR.strings.export_epub_running)
            } else {
                context.stringResource(MR.strings.export_epub_progress, novel.title)
            }
            val fileName = names.next(mode.bookTitle(novel.title, translatedWord)).takeIf { toFolder }
            val outcome = runCatchingCancellable { export(novel, target, fileName, writer, run, shownTitle) }
                .onFailure { logcat(LogPriority.ERROR, it) { "Could not export novel ${novel.id}" } }
            if (outcome.getOrDefault(false)) written++ else failed += novel
        }
        notifyResult(
            context,
            when {
                failed.isEmpty() -> context.pluralStringResource(MR.plurals.export_epub_done, written, written)
                failed.any { it.id in hidden } ->
                    context.pluralStringResource(MR.plurals.export_epub_failed_count, failed.size, failed.size)
                else -> context.stringResource(MR.strings.export_epub_failed, failed.joinToString { it.title })
            },
            untranslated.takeIf { it > 0 }
                ?.let { context.pluralStringResource(MR.plurals.export_epub_untranslated, it, it) },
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
    ): Boolean {
        val onDevice = downloadedTexts.chaptersOf(novel.id, sourceScoped = false).onDisk
        val chosen = run?.let { chaptersInRun(onDevice, it) { chapter -> chapter.id } } ?: onDevice
        if (chosen.isEmpty()) return false
        val owners = novelRepository.ownersOf(chosen)
        // Pinned as the export begins, so the book's language and every chapter in it agree
        val pinnedTarget = translation.targetLanguage()
        // Filled as chapters are translated, read once they are all written
        val engines = LinkedHashSet<String>()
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
            translatedBy = { engines.toList() },
            chapters = chosen.map { chapter ->
                val sourceId = owners[chapter.novelId]?.source
                ExportChapter(chapter.name, chapter.url, { imageRequests.localPicture(it, sourceId) }) {
                    // Read once: a translation prepared from this copy never fetches the chapter if it goes meanwhile
                    val raw =
                        downloadedTexts.storedText(chapter, owners) ?: throw IOException("Missing ${chapter.name}")
                    val stored = downloadedTexts.htmlOf(raw, chapter)
                    if (mode ==
                        EpubTextMode.ORIGINAL
                    ) {
                        stored
                    } else {
                        translated(chapter, raw, stored, pinnedTarget, engines)
                    }
                }
            },
        )
        val write: suspend (OutputStream) -> Unit = { out ->
            writer.write(book, out) { done ->
                progress.setContentTitle(shownTitle).setProgress(chosen.size, done, false)
                context.notify(Notifications.ID_EPUB_EXPORT_PROGRESS, progress.build())
            }
        }
        if (fileName != null) {
            val folder = UniFile.fromUri(context, target) ?: throw IOException("No folder")
            folder.writeBookNamed(context, fileName, write)
        } else {
            // A file the picker named, which the reader chose to create or to replace.
            (UniFile.fromUri(context, target) ?: throw IOException("No file")).writeBookOver(context, write)
        }
        return true
    }

    /**
     * [chapter] translated as [mode] asks, joining its chapter's job so an export and the queue never pay twice; [stored]
     * when it was not, counted as untranslated unless it needed no translation. Exported chapters are translated in
     * order, for names to be learned.
     */
    private suspend fun translated(
        chapter: NovelChapter,
        raw: String,
        stored: String,
        target: String,
        engines: MutableSet<String>,
    ): String {
        val prepared = preparedChapters.of(chapter, raw)
        // Read per chapter, since an engine switched to a paid one mid-export must not pay for the rest
        val asked = inputData.getString(KEY_ASKED)
        val agreed = asked?.let(::Payees)
        val consent = if (exportMayPay(translation.payeesNow, agreed)) Consent.Agreed { agreed } else Consent.KeptOnly
        val result = translation.translateInto(target, chapter, prepared, consent) { !isStopped }
        val answeredBy = when (val status = result.status) {
            is TranslationStatus.Translated -> status.engine
            is TranslationStatus.Polished -> status.engine
            else -> null
        }
        return when (result.status) {
            is TranslationStatus.Translated, is TranslationStatus.Polished -> {
                engines += creditedEngines(answeredBy.orEmpty())
                if (mode == EpubTextMode.BOTH) {
                    TranslationSegments.withOriginals(result.content.text, result.originals)
                } else {
                    result.content.text
                }
            }
            // Already in the target language, or no text to translate: the original is what was asked for, with the
            // names the reader respells there
            TranslationStatus.Off, TranslationStatus.AsWritten -> GlossarySwap.respellHtml(
                stored,
                result.names,
                TranslationSegments.isSpaced(target),
            )
            is TranslationStatus.Original -> stored.also { untranslated++ }
        }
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
        private const val WORK_NAME = "NovelEpubExport"
        private val exportLock = Mutex()
        private val startLock = Mutex()
        private const val KEY_TARGET = "target"
        private const val KEY_TO_FOLDER = "to_folder"
        private const val KEY_PICTURES = "pictures"
        private const val KEY_FROM = "from"
        private const val KEY_FIRST_ID = "first_id"
        private const val KEY_LAST_ID = "last_id"
        private const val KEY_MODE = "mode"
        private const val KEY_ASKED = "asked"
        private const val NO_RUN = -1L

        /**
         * Exports [novelIds] to [target]: a file for one novel, a folder ([toFolder]) for several. [run] picks a run of
         * the chapters on the device, null exporting them all. [asked] is the billing engine the user said yes to.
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
        ) {
            val request = OneTimeWorkRequestBuilder<NovelEpubExportWorker>()
                .addTag(WORK_NAME)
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
                    ),
                )
                .build()
            // On the app scope, since the ids are written to disk first and the caller is on Main.
            context.appGraph.appCoroutineScope.launchIO {
                val workManager = context.workManager
                val queued = queueExport(
                    EpubExportIds(context),
                    request.id,
                    novelIds,
                    unfinished = {
                        workManager.getWorkInfosByTagFlow(WORK_NAME).first()
                            .filterNot { it.state.isFinished }
                            .mapTo(HashSet()) { it.id }
                    },
                    enqueue = { workManager.enqueue(request).await() },
                )
                // The library already cleared its selection, so this notice is all that says the export never began.
                if (!queued) {
                    notifyResult(
                        context,
                        context.pluralStringResource(MR.plurals.export_epub_failed_count, novelIds.size, novelIds.size),
                    )
                }
            }
        }

        /**
         * Writes [novelIds] for [work] and enqueues it, locked with the enqueue awaited, so the next export's prune
         * sees this one unfinished and keeps its ids. False, with nothing queued, when the ids cannot be written.
         */
        internal suspend fun queueExport(
            ids: EpubExportIds,
            work: UUID,
            novelIds: List<Long>,
            unfinished: suspend () -> Set<UUID>,
            enqueue: suspend () -> Unit,
        ): Boolean = startLock.withLock {
            val unfinishedWork = unfinished()
            val _ = runCatchingCancellable {
                ids.prune(unfinishedWork)
                ids.write(work, novelIds)
            }
                .onFailure { logcat(LogPriority.ERROR, it) { "Could not save an EPUB export's novels" } }
                .getOrNull() ?: return@withLock false
            enqueue()
            true
        }

        private fun notifyResult(context: Context, title: String, text: String? = null) {
            context.notify(Notifications.ID_EPUB_EXPORT_RESULT, Notifications.CHANNEL_COMMON) {
                setSmallIcon(MaterialSymbolsR.drawable.rounded_book)
                setContentTitle(title)
                if (text != null) setContentText(text)
                setAutoCancel(true)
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

/** [chapters] from [run]'s first to its last, or none once either is off the device. */
internal fun <T> chaptersInRun(chapters: List<T>, run: EpubRun, id: (T) -> Long): List<T> {
    val first = chapters.indexOfFirst { id(it) == run.firstId }
    val last = chapters.indexOfFirst { id(it) == run.lastId }
    return if (first < 0 || last < first) emptyList() else chapters.subList(first, last + 1)
}
