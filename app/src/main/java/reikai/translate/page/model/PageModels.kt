package reikai.translate.page.model

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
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

    /** The bytes still to fetch before every page model the chosen reader needs is on the device. */
    fun missingBytes(): Long = missingBytes(preferences.pageReader().get())

    /** The bytes still to fetch before every page model [reader] needs is on the device. */
    fun missingBytes(reader: String): Long = downloader.missingBytes(needed(reader))

    /** Fetches the missing models in the background, on Wi-Fi alone while the setting says so. */
    fun download() = PageModelWorker.start(context, wifiOnly = preferences.modelsWifiOnly().get())

    /** Called as Wi-Fi only changes, so a download waiting for Wi-Fi does not wait on after it is turned off. */
    suspend fun wifiOnlyChanged(wifiOnly: Boolean) = PageModelWorker.requeueIfWaiting(context, wifiOnly)

    /** The bytes the page models take on the device. */
    fun bytesOnDisk(): Long = downloader.bytesOnDisk()

    /**
     * Deletes the page models and turns Translate manga pages off, since nothing would fetch them again while it
     * stayed on. A download under way is stopped first, so it cannot write a model back.
     */
    suspend fun delete(): Boolean {
        preferences.translateMangaPages().set(false)
        PageModelWorker.stop(context)
        return withIOContext { downloader.deleteAll() }
    }

    internal suspend fun fetch(progress: (done: Long, total: Long) -> Unit) =
        downloader.fetch(needed(preferences.pageReader().get()), progress)

    // An engine that reads images reads the text itself, so manga-ocr is fetched only for the phone's own reader
    private fun needed(reader: String): List<PageModel> =
        if (reader == TranslationPreferences.PAGE_READER_PHONE) {
            PageModel.entries
        } else {
            PageModel.entries - PHONE_READER_ONLY
        }

    private companion object {
        const val DIR = "page-models"
        val PHONE_READER_ONLY =
            setOf(PageModel.MANGA_OCR_ENCODER, PageModel.MANGA_OCR_DECODER, PageModel.MANGA_OCR_VOCAB)
    }
}
