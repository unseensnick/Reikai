package reikai.novel.export

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.novel.model.NovelChapter
import reikai.novel.content.NovelChapterContent
import reikai.novel.download.NovelDownloadedTexts
import reikai.translate.ChapterTranslationService
import reikai.translate.Consent
import reikai.translate.NovelChapterTranslation.Translation
import reikai.translate.PreparedChapters
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStatus.Reason
import java.io.IOException
import kotlin.time.Instant

/** What decides whether a translated book asks before it is written. */
class ExportedChaptersTest {

    private val whole = TranslationStatus.Translated("Claude", "ko", "en")

    // What each chapter gives read from what is kept, whatever the record of finished chapters says
    @ParameterizedTest(name = "{0}: waits {1}, having read {2}")
    @CsvSource(
        "'whole,whole', false, 'whole,whole'",
        "'whole,short,whole', true, 'whole,short'",
        "'gone,unreadable', false, ''",
        "'off,written', false, 'off,written'",
        "'unread', false, 'unread'",
    )
    fun `a book waits for a tap where a chapter in it does as the reader would open it`(
        chapters: String,
        waits: Boolean,
        read: String,
    ) = runTest {
        val opened = mutableListOf<String>()
        val rows = chapters.split(",").mapIndexed { i, name -> chapter(i.toLong(), name) }
        val texts = mockk<NovelDownloadedTexts> {
            coEvery { storedText(any(), any()) } answers {
                when (val name = firstArg<NovelChapter>().name) {
                    "gone" -> null
                    "unreadable" -> throw IOException()
                    else -> name
                }
            }
        }
        val prepared = mockk<PreparedChapters> {
            coEvery { of(any(), any()) } answers { NovelChapterContent(secondArg(), isPlainText = false) }
        }
        val service = mockk<ChapterTranslationService> {
            every { targetLanguage() } returns "en"
            coEvery { translateInto("en", any(), any(), Consent.KeptOnly, any()) } answers {
                val text = thirdArg<NovelChapterContent>()
                opened += text.text
                Translation(text, statusOf(text.text))
            }
        }

        ExportedChapters(texts, prepared, service, mockk(relaxed = true)).waitForTranslate(rows) shouldBe waits

        opened.joinToString(",") shouldBe read
    }

    private fun chapter(id: Long, name: String) = NovelChapter(
        id = id, novelId = 1, url = "/$id", name = name, read = false, bookmark = false, lastTextProgress = 0,
        chapterNumber = 1.0, sourceOrder = id, dateFetch = Instant.fromEpochMilliseconds(0), dateUpload = null,
        page = "",
    )

    private fun statusOf(kind: String) = when (kind) {
        "whole" -> whole
        "short" -> TranslationStatus.Original(Reason.NOT_ASKED)
        "off" -> TranslationStatus.Off
        "written" -> TranslationStatus.AsWritten
        else -> TranslationStatus.Original(Reason.ENGINE_FAILED)
    }
}
