package reikai.translate.page.model

import android.content.Context
import androidx.work.WorkInfo
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import reikai.domain.translate.TranslationPreferences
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

    /** Emits once a fetch leaves its models on the device. */
    val landed: Flow<Unit>
        field = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Where the models the chosen reader needs stand, read again as a download moves on or the reader changes, so
     * nothing waits on a download that ended without them.
     */
    val state: Flow<PageModelsState>
        get() = combine(PageModelWorker.runs(context), preferences.pageReader().changes()) { runs, _ -> runs }
            .map { runs -> pageModelsState(withIOContext { missingBytes() } == 0L, runs) }
            .distinctUntilChanged()

    /** The bytes still to fetch before every page model the chosen reader needs is on the device. */
    fun missingBytes(): Long = missingBytes(preferences.pageReader().get())

    /** The bytes still to fetch before every page model [reader] needs is on the device. */
    fun missingBytes(reader: String): Long = downloader.missingBytes(needed(reader))

    /** The bytes still to fetch before Check readings can run, which no page waits on. */
    fun checkMissingBytes(): Long = downloader.missingBytes(CHECK_READINGS.toList())

    /** Whether Check readings' models are all on the device. */
    fun checksReady(): Boolean = checkMissingBytes() == 0L

    /** Fetches the missing models in the background, on Wi-Fi alone while the setting says so. */
    fun download() = PageModelWorker.start(context, wifiOnly = preferences.modelsWifiOnly().get())

    /** Fetches Check readings' models too, after any download under way, which chose its files without them. */
    fun downloadChecks() = PageModelWorker.startAfter(context, wifiOnly = preferences.modelsWifiOnly().get())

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
        return withIOContext { downloader.deleteAll() }
    }

    internal suspend fun fetch(progress: (done: Long, total: Long) -> Unit): Boolean {
        val reader = preferences.pageReader().get()
        val checks = preferences.pageCheckReadings().get() && reader != TranslationPreferences.PAGE_READER_PHONE
        return downloader.fetch((needed(reader) + if (checks) CHECK_READINGS else emptySet()).distinct(), progress)
            .also { whole -> if (whole) landed.tryEmit(Unit) }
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
        val CHECK_READINGS_ONLY = setOf(PageModel.TEXT_RECOGNISER, PageModel.TEXT_RECOGNISER_CHARACTERS)
        val CHECK_READINGS = PHONE_READER_ONLY + CHECK_READINGS_ONLY
    }
}

/** Where the page models stand: on the device, on their way, never fetched or taken off, or a download failed. */
enum class PageModelsState { READY, DOWNLOADING, MISSING, FAILED }

/** [runs] are the download's runs by state; one still going outranks a failed one before it. */
internal fun pageModelsState(ready: Boolean, runs: List<WorkInfo.State>): PageModelsState = when {
    ready -> PageModelsState.READY
    runs.any { !it.isFinished } -> PageModelsState.DOWNLOADING
    WorkInfo.State.FAILED in runs -> PageModelsState.FAILED
    // A cancelled download is the user's own choice, so it asks again rather than offering a retry
    else -> PageModelsState.MISSING
}
