package reikai.translate.page.model

import android.content.Context
import androidx.work.WorkInfo
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import reikai.domain.translate.TranslationPreferences
import reikai.translate.ModelsState
import reikai.translate.TranslationPlanning.PageReaderSetup
import tachiyomi.core.common.util.lang.withIOContext
import java.io.File

/**
 * The manga page models on this device, kept apart from the backup since they are hundreds of megabytes the app can
 * fetch again. [download] runs in [PageModelWorker], so a download outlives the screen that asked for it.
 */
@Inject
@SingleIn(AppScope::class)
class PageModels(
    private val context: Context,
    network: () -> NetworkHelper,
    private val preferences: TranslationPreferences,
) {
    private val downloader = ModelDownloader({ network().client }, File(context.noBackupFilesDir, DIR))

    fun fileOf(model: PageModel): File = downloader.fileOf(model)

    /**
     * Where the models the chosen reader needs stand, read again as a download moves on or the reader changes, so
     * nothing waits on a download that ended without them.
     */
    val state: Flow<ModelsState>
        get() = combine(PageModelWorker.runs(context), preferences.pageReader().changes()) { runs, _ -> runs }
            .map { runs -> pageModelsState(withIOContext { missingBytes() } == 0L, runs) }
            .distinctUntilChanged()

    /** The bytes still to fetch before every page model the chosen reader needs is on the device. */
    fun missingBytes(): Long = missingBytes(preferences.pageReader().get())

    /** The bytes still to fetch before every page model [reader] needs is on the device. */
    fun missingBytes(reader: String): Long = downloader.missingBytes(needed(reader))

    /** The bytes still to fetch before Check readings can run, which no page waits on, Korean's recogniser included. */
    fun checkMissingBytes(): Long = downloader.missingBytes(CHECK_READINGS.toList())

    /**
     * Whether Check readings can run: its models are on the device, Korean's recogniser aside, which came in a later
     * release than the rest, so a check set up before it keeps checking Japanese and Chinese pages without it.
     */
    fun checksReady(): Boolean = checkFiles().ready

    /** Whether Korean pages go unchecked for want of Korean's own recogniser. */
    fun koreanCheckMissing(): Boolean = checkFiles().koreanMissing

    // What Check readings' files held when last read: read once, then again only where they change (a download, a
    // delete), so a tap planning a chapter, which asks whether checks run, reads memory rather than the disk
    @Volatile private var checkFiles: CheckFiles? = null

    private class CheckFiles(val ready: Boolean, val koreanMissing: Boolean)

    private fun checkFiles(): CheckFiles = checkFiles ?: readCheckFiles()

    private fun readCheckFiles() = CheckFiles(
        ready = downloader.missingBytes((CHECK_READINGS - KOREAN_CHECK).toList()) == 0L,
        koreanMissing = downloader.missingBytes(KOREAN_CHECK.toList()) > 0L,
    ).also { checkFiles = it }

    /** Reads Check readings' files again, after something changed them. */
    internal fun refreshCheckFiles() {
        val _ = readCheckFiles()
    }

    /** Fetches the missing models in the background, on Wi-Fi alone while the setting says so. */
    fun download() = PageModelWorker.start(context, wifiOnly = preferences.modelsWifiOnly().get())

    /**
     * Fetches what the settings now want, Check readings' models or another reader's, after any download under way,
     * which chose its files when it began and would leave them out.
     */
    fun downloadChanged() = PageModelWorker.startAfter(context, wifiOnly = preferences.modelsWifiOnly().get())

    /** Called as Wi-Fi only changes, so a download waiting for Wi-Fi does not wait on after it is turned off. */
    suspend fun wifiOnlyChanged(wifiOnly: Boolean) = PageModelWorker.requeueIfWaiting(context, wifiOnly)

    /** The bytes the page models take on the device. */
    fun bytesOnDisk(): Long = downloader.bytesOnDisk()

    /**
     * Deletes the page models and turns Translate manga pages and Check readings off, since nothing would fetch them
     * again while they stayed on. A download under way is stopped first, so it cannot write a model back.
     */
    suspend fun delete(): Boolean {
        preferences.translateMangaPages().set(false)
        preferences.pageCheckReadings().set(false)
        PageModelWorker.stop(context)
        return withIOContext { downloader.deleteAll().also { refreshCheckFiles() } }
    }

    // A model a later release dropped goes before anything is fetched, so its megabytes do not stay behind
    internal suspend fun fetch(reader: PageReaderSetup, progress: (done: Long, total: Long) -> Unit): Boolean {
        downloader.dropUnlisted(PageModel.entries)
        return downloader.fetch(wanted(reader), progress).also { refreshCheckFiles() }
    }

    /** The models a download fetches: those the chosen reader needs, and Check readings' while it runs on [reader]. */
    internal fun wanted(reader: PageReaderSetup): List<PageModel> {
        val checks = (reader as? PageReaderSetup.Engine)?.checks.let { it != null && it != PageReaderSetup.Checks.OFF }
        return (needed(preferences.pageReader().get()) + if (checks) CHECK_READINGS else emptySet()).distinct()
    }

    // An engine that reads images reads the text itself, so manga-ocr is fetched only for the phone's own reader, or
    // for Check readings, whose models no page waits on
    private fun needed(reader: String): List<PageModel> =
        if (reader == TranslationPreferences.PAGE_READER_PHONE) {
            PageModel.entries - CHECK_READINGS_ONLY
        } else {
            PageModel.entries - PHONE_READER_ONLY - CHECK_READINGS_ONLY
        }

    private companion object {
        const val DIR = "page-models"
        val PHONE_READER_ONLY =
            setOf(PageModel.MANGA_OCR_ENCODER, PageModel.MANGA_OCR_DECODER, PageModel.MANGA_OCR_VOCAB)
        val KOREAN_CHECK = setOf(PageModel.KOREAN_RECOGNISER, PageModel.KOREAN_RECOGNISER_CHARACTERS)
        val CHECK_READINGS_ONLY = setOf(PageModel.TEXT_RECOGNISER, PageModel.TEXT_RECOGNISER_CHARACTERS) + KOREAN_CHECK
        val CHECK_READINGS = PHONE_READER_ONLY + CHECK_READINGS_ONLY
    }
}

/** [runs] are the download's runs by state; one still going outranks a failed one before it. */
internal fun pageModelsState(ready: Boolean, runs: List<WorkInfo.State>): ModelsState = when {
    ready -> ModelsState.READY
    runs.any { !it.isFinished } -> ModelsState.DOWNLOADING
    WorkInfo.State.FAILED in runs -> ModelsState.FAILED
    // A cancelled download is the user's own choice, so it asks again rather than offering a retry
    else -> ModelsState.MISSING
}
