package reikai.data.local

import android.content.Context
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.EpubPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import reikai.source.local.isLocalVolumeExtras
import reikai.source.local.volumeExtras
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.Format

/** The loader for a local-source [chapter]'s pages, for the reader and the background translation queue alike. */
fun LocalSource.pageLoader(context: Context, chapter: Chapter): PageLoader =
    when (val format = getFormat(chapter.toSChapter())) {
        // An Extras chapter, addressed by its volume folder, opens that folder without its cover
        is Format.Directory -> if (isLocalVolumeExtras(chapter.url)) {
            DirectoryPageLoader(format.file, pages = ::volumeExtras)
        } else {
            DirectoryPageLoader(format.file)
        }
        is Format.Archive -> ArchivePageLoader(format.file.archiveReader(context))
        is Format.Epub -> EpubPageLoader(format.file.epubReader(context))
    }
