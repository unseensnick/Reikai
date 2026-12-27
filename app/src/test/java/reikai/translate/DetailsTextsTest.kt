package reikai.translate

import android.media.MediaScannerConnection
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.GlossaryTerm
import reikai.translate.ChapterListNames.End
import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.util.resetVirtualDispatchers
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import reikai.util.virtualDispatchers
import java.io.File

/** A details page's title, description and tags, paid for once and kept in its series' folder, on a real disk. */
class DetailsTextsTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() {
        virtualDispatchers()
        stubUniFileStatics()
        mockkStatic(MediaScannerConnection::class)
        every { MediaScannerConnection.scanFile(any(), any(), any(), any()) } just Runs
    }

    @AfterEach
    fun restoreStatics() {
        unstubUniFileStatics()
        unmockkStatic(MediaScannerConnection::class)
        resetVirtualDispatchers()
    }

    private fun TestScope.app(engine: CountingEngine = CountingEngine("Example AI")) =
        DetailsTranslationApp(this, root, engine)

    private suspend fun DetailsTranslationApp.ask(
        texts: PageTexts = PAGE,
        wanted: Collection<String> = texts.all,
        consent: Consent = agreed(),
        isWanted: () -> Boolean = { true },
    ) = this.texts.ask(texts, wanted, consent, isWanted = isWanted)

    private fun DetailsTranslationApp.agreed() = Consent.Agreed(Tap()) { Payees(Spending.payee(engine)) }

    @Test
    fun `a look at a page nothing is kept of says what a tap would ask, and asks nothing`() = runTest {
        val app = app()

        val look = app.texts.look(PAGE)

        look.missing shouldBe PAGE.all
        look.requests shouldBe 2
        look.from shouldBe "ko"
        app.engine.requests shouldBe emptyList()
    }

    @Test
    fun `one tap sends the title and tags in one request, then the description in its own`() = runTest {
        val app = app()

        val (look, end) = app.ask()

        app.engine.requests shouldBe listOf(listOf(TITLE, "판타지"), listOf(DESCRIPTION))
        look.translations shouldBe PAGE.all.associateWith { "Example AI $it" }
        end shouldBe End.Done
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `what is kept shows after the cache is gone and another engine is picked, credited to who gave it`(
        type: StoredType,
    ) = runTest {
        val page = PAGE.copy(series = DetailsTranslationApp.seriesOf(type))
        val before = app()
        val _ = before.ask(page)
        before.cache.clear()
        val other = CountingEngine("Other")

        val look = before.restarted(other).texts.look(page)

        look.translations[TITLE] shouldBe "Example AI $TITLE"
        look.engines shouldBe setOf("Example AI")
        look.missing shouldBe emptyList()
    }

    // Both types, a request listing only what stands in its texts
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a page's requests list the names its merged series knows, which ask for nothing kept again`(
        type: StoredType,
    ) = runTest {
        val page = PAGE.copy(series = DetailsTranslationApp.seriesOf(type))
        val app = app()
        val another = EntryId.of(type, 2) to listOf(
            GlossaryTerm("서윤", "Seoyún", learned = true, language = "es"),
            GlossaryTerm("서윤", "Seoyun", learned = true, language = "en"),
        )
        app.spellings.members = listOf(another, page.series.series to emptyList())
        val _ = app.ask(page)

        app.engine.terms shouldBe listOf(listOf("서윤" to "Seoyun"), emptyList())
        app.spellings.members = emptyList()
        app.texts.look(page).missing shouldBe emptyList()
    }

    // As an engine told a name writes it
    private fun CountingEngine.writesListedNames() {
        answer = { text -> terms.last().fold("Plain $text") { said, (name, spelling) -> said.replace(name, spelling) } }
    }

    // One answer serves every series with that text, so the user's word for it in one would show in another
    @ParameterizedTest(name = "{0}, spelled in series {1}")
    @CsvSource("MANGA, 1", "MANGA, 2", "NOVELS, 1", "NOVELS, 2")
    fun `no name of the user's is told, so another series with the tag shows its own answer`(
        type: StoredType,
        member: Long,
    ) = runTest {
        val app = app().apply { engine.writesListedNames() }
        val users = listOf(GlossaryTerm("판타지", "MyWord"), GlossaryTerm("서윤", "Mine"))
        val learned = listOf(GlossaryTerm("서윤", "Seoyun", learned = true))
        if (member == 1L) users.forEach { app.glossary.put(type, 1, it) } else app.glossary.learn(type, 1, learned)
        app.spellings.members = listOf(EntryId.of(type, 2) to users, EntryId.of(type, 1) to emptyList())
        val _ = app.ask(PAGE.copy(series = DetailsTranslationApp.seriesOf(type)))
        val other = PageTexts(DetailsTranslationApp.seriesOf(type, id = 3), null, null, listOf("판타지"))
        val shown = app.texts.look(other).translations
        app.cache.clear()

        val (asked, _) = app.ask(other)

        app.engine.terms shouldBe List(3) { emptyList() }
        (shown to asked.translations) shouldBe (mapOf("판타지" to "Plain 판타지") to mapOf("판타지" to "Plain 판타지"))
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a learned name standing in a tag is not told with it, only where its title goes alone`(
        type: StoredType,
    ) = runTest {
        val app = app().apply { engine.writesListedNames() }
        val names = listOf(GlossaryTerm("서윤", "Seoyun", learned = true), GlossaryTerm("이야기", "Tale", learned = true))
        app.glossary.learn(type, 1, names)
        val page = PageTexts(DetailsTranslationApp.seriesOf(type), TITLE, null, listOf("서윤물"))

        val (look, _) = app.ask(page)
        val _ = app.ask(page.copy(title = "서윤", tags = emptyList()))

        look.translations["서윤물"] shouldBe "Plain 서윤물"
        app.engine.terms shouldBe listOf(listOf("이야기" to "Tale"), listOf("서윤" to "Seoyun"))
    }

    @Test
    fun `an answer that is the text as it was is kept, neither shown nor credited`() = runTest {
        val app = app()
        app.engine.answer = { "$it!" }
        val _ = app.ask(PAGE.copy(title = "Madrid", description = null, tags = emptyList()))

        val look = app.restarted().texts.look(PAGE.copy(title = "Madrid", description = null, tags = emptyList()))

        look.translations shouldBe emptyMap()
        look.engines shouldBe emptySet()
        look.missing shouldBe emptyList()
    }

    // The dialog before this page cached its answers and filed none
    @Test
    fun `an answer only the cache holds shows, and the next tap files it`() = runTest {
        val app = app()
        val _ = app.ask(PAGE.copy(description = null, tags = emptyList()))
        root.listFiles().orEmpty().forEach { it.deleteRecursively() }

        val next = app.restarted()
        val shown = next.texts.look(PAGE).translations.keys
        val _ = next.ask()
        next.cache.clear()

        shown shouldBe setOf(TITLE)
        next.restarted().texts.look(PAGE).missing shouldBe emptyList()
        app.engine.requests.flatten().count { it == TITLE } shouldBe 1
    }

    @Test
    fun `a description its source changed is asked for by itself`() = runTest {
        val app = app()
        val _ = app.ask()

        val _ = app.ask(PAGE.copy(description = "새 설명"))

        app.engine.requests.last() shouldBe listOf("새 설명")
    }

    @Test
    fun `Delete translation of the chapters leaves the page's own texts, and Clear takes them`() = runTest {
        val app = app()
        val _ = app.ask()
        app.cache.clear()

        app.folder.delete(listOf(PAGE.series.chapter(10, TITLE, "/c"))) shouldBe true
        val afterDelete = app.restarted().texts.look(PAGE).missing
        val _ = app.storage.clear()

        afterDelete shouldBe emptyList()
        app.restarted().texts.look(PAGE).missing shouldBe PAGE.all
    }

    // Else a chapter named as its series would show a name again after its translation was deleted
    @Test
    fun `a chapter named as its series is not given the title's translation`() = runTest {
        val app = app()
        val _ = app.ask()

        app.names.look(listOf(PAGE.series.chapter(10, TITLE, "/c"))).names shouldBe emptyMap()
    }

    @ParameterizedTest(name = "a text {0} read as {1}: asked {2}")
    @CsvSource(
        "가나다, ko, true",
        "An English blurb, en, false",
        "Ein Text, de, true",
        "Action,, true",
        "12+, , false",
    )
    fun `a text already in the reader's language is not asked for`(text: String, read: String?, isAsked: Boolean) =
        runTest {
            val app = app()
            app.identifiedAs = { read }

            app.texts.look(PageTexts(PAGE.series, TITLE, text, emptyList())).missing.contains(text) shouldBe isAsked
        }

    // A source of many languages often writes its descriptions in the reader's own
    @Test
    fun `of a page in two languages only what the reader cannot read is asked for`() = runTest {
        val app = app()
        app.sourceLanguage = "all"
        app.identifiedAs = { if (it == TITLE) "ko" else "en" }

        val look = app.texts.look(PageTexts(PAGE.series, TITLE, "An English blurb, longer than its title", emptyList()))

        look.missing shouldBe listOf(TITLE)
    }

    // Else it would be offered to be paid for again
    @Test
    fun `while what is kept cannot be read nothing is offered to ask for`() = runTest {
        val app = app()
        val _ = app.ask()
        app.cache.clear()
        root.walk().first { it.name.startsWith("names.en.") }.let { it.delete() && it.mkdirs() } shouldBe true

        val look = app.restarted().texts.look(PAGE)

        (look.isUnread to look.missing) shouldBe (true to emptyList())
    }

    @Test
    fun `a page left while its request is out keeps the answer it paid for`() = runTest {
        val app = app()
        app.engine.gate = CompletableDeferred()
        var isOpen = true
        val page = launch { val _ = app.ask(isWanted = { isOpen }) }
        advanceUntilIdle()

        isOpen = false
        page.cancel()
        app.engine.gate!!.complete(Unit)
        advanceUntilIdle()

        app.restarted().texts.look(PAGE).missing shouldBe listOf(DESCRIPTION)
        app.engine.requests.size shouldBe 1
    }

    @Test
    fun `an engine that charges is sent nothing no tap agreed to`() = runTest {
        val app = app()

        val (_, end) = app.ask(consent = Consent.FREE)

        end shouldBe End.NotAgreed
        app.engine.requests shouldBe emptyList()
    }

    @Test
    fun `a page stopped before its request sends none`() = runTest {
        val app = app()

        val (_, end) = app.ask(isWanted = { false })

        end shouldBe End.Stopped
        app.engine.requests shouldBe emptyList()
    }

    @Test
    fun `only what the ask counted is sent`() = runTest {
        val app = app()

        val _ = app.ask(wanted = listOf(TITLE))

        app.engine.requests shouldBe listOf(listOf(TITLE))
    }

    @Test
    fun `an engine's refusal is the end the page shows`() = runTest {
        val app = app()
        app.engine.error = ErrorCode.QUOTA_EXCEEDED

        app.ask().second shouldBe End.Failed(ErrorCode.QUOTA_EXCEEDED)
    }

    // Free sites' descriptions are what a model declines, and the title and tags are paid for by then
    @ParameterizedTest(name = "{0}: {1} requests")
    @CsvSource("DECLINED, 2", "QUOTA_EXCEEDED, 2")
    fun `a refused description leaves the title and tags kept, and only it is asked again`(
        error: ErrorCode,
        requests: Int,
    ) = runTest {
        val app = app()
        app.engine.refuses = { error.takeIf { _ -> DESCRIPTION in it } }

        val (look, end) = app.ask()

        end shouldBe End.Failed(error)
        look.translations.keys shouldBe setOf(TITLE, "판타지")
        app.engine.requests.size shouldBe requests
        app.restarted().texts.look(PAGE).missing shouldBe listOf(DESCRIPTION)
    }

    @ParameterizedTest(name = "{0}: the description sent {1}")
    @CsvSource("DECLINED, true", "QUOTA_EXCEEDED, false")
    fun `a refused title keeps the description from being sent only where that would stop it too`(
        error: ErrorCode,
        isSent: Boolean,
    ) = runTest {
        val app = app()
        app.engine.refuses = { error.takeIf { _ -> TITLE in it } }

        val (_, end) = app.ask()

        end shouldBe End.Failed(error)
        app.engine.requests.contains(listOf(DESCRIPTION)) shouldBe isSent
    }

    // As a kill mid-write or a half finished sync leaves one, which no later read can mend
    @ParameterizedTest(name = "changed {0} hours ago: offered {1}")
    @CsvSource("25, true", "23, false")
    fun `a names file corrupt for a day no longer keeps the page from being asked for`(
        hours: Long,
        isOffered: Boolean,
    ) =
        runTest {
            val app = app()
            val _ = app.ask()
            app.cache.clear()
            val file = root.walk().first { it.name.startsWith("names.en.") }
            file.writeText(file.readText().take(40))
            file.setLastModified(System.currentTimeMillis() - hours * 60 * 60 * 1000) shouldBe true

            val look = app.restarted().texts.look(PAGE)

            look.missing.isNotEmpty() shouldBe isOffered
            look.isUnread shouldBe !isOffered
            file.readText().length shouldBe 40
        }

    @Test
    fun `two pages asking at once pay once`() = runTest {
        val app = app()
        app.engine.gate = CompletableDeferred()
        val pages = List(2) { async { app.ask() } }
        advanceUntilIdle()
        app.engine.gate!!.complete(Unit)
        advanceUntilIdle()

        pages.map { it.await().first.translations.size } shouldBe listOf(3, 3)
        app.engine.requests.size shouldBe 2
    }

    private companion object {
        const val TITLE = "서윤의 이야기"
        const val DESCRIPTION = "옛날 옛적에"
        val PAGE = PageTexts(
            DetailsTranslationApp.seriesOf(StoredType.MANGA),
            title = TITLE,
            description = DESCRIPTION,
            tags = listOf("판타지"),
        )
    }
}
