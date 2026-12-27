@file:OptIn(EngineTransport::class)

package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.FakeSpellings
import reikai.translate.TranslationPlanning
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ListedModel
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationEngines
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/** The model picker's list: only the newest ask's answer lands, and a refusal says why. */
class SettingsTranslationModelListingTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    /** Answers each ask for its models with the next of [answers]. */
    private class Server(private vararg val answers: suspend () -> List<ListedModel>) : TranslationEngine {
        override val id = 7L
        override val name = "Server"
        override val requiresApiKey = false
        override val isOffline = false
        override val tags = TagHandling.AS_WRITTEN
        private var asked = 0
        override suspend fun models() = answers[asked++]()
        override suspend fun translate(request: TranslationRequest) = TranslationResult.Success(request.texts)
    }

    @Test
    fun `an older listing's late answer never lands over a newer one`() = runTest {
        val older = CompletableDeferred<List<ListedModel>>()
        val newer = CompletableDeferred<List<ListedModel>>()
        val server = Server({ older.await() }, { newer.await() })
        val model = listingModel()

        model.listModels(server, KEY)
        advanceUntilIdle()
        model.listModels(server, KEY)
        advanceUntilIdle()
        older.complete(listOf(ListedModel("old")))
        advanceUntilIdle()

        model.models.value shouldBe ModelListing.Loading(KEY)
        newer.complete(listOf(ListedModel("new")))
        advanceUntilIdle()
        model.models.value shouldBe ModelListing.Listed(KEY, listOf(ListedModel("new")))
    }

    @Test
    fun `a closed picker stays closed when its answer lands late`() = runTest {
        val answer = CompletableDeferred<List<ListedModel>>()
        val model = listingModel()

        model.listModels(Server({ answer.await() }), KEY)
        advanceUntilIdle()
        model.closeModels()
        answer.complete(listOf(ListedModel("late")))
        advanceUntilIdle()

        model.models.value shouldBe ModelListing.Closed
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    fun `a refused listing names its kind and the engine's words`(thrown: Exception, failed: ModelListing.Failed) =
        runTest {
            val model = listingModel()

            model.listModels(Server({ throw thrown }), KEY)
            advanceUntilIdle()

            model.models.value shouldBe failed
        }

    companion object {
        private const val KEY = "translation_ai_model_test"

        @JvmStatic
        fun refusals() = listOf(
            Arguments.of(
                TranslationFailure("HTTP 401: bad key", ErrorCode.API_KEY_INVALID),
                ModelListing.Failed(KEY, ErrorCode.API_KEY_INVALID, "HTTP 401: bad key"),
            ),
            Arguments.of(
                IllegalStateException("socket closed"),
                ModelListing.Failed(KEY, ErrorCode.UNKNOWN, "socket closed"),
            ),
            // No message of its own, so the kind of error is all there is to show
            Arguments.of(
                IllegalStateException(),
                ModelListing.Failed(KEY, ErrorCode.UNKNOWN, "IllegalStateException"),
            ),
        )
    }
}

/** A Settings, Translation model driven only through its model listing; the rest of its setup is never read. */
internal fun listingModel(): SettingsTranslationModel {
    val engines = mockk<TranslationEngines>(relaxed = true)
    val planning = TranslationPlanning(
        TranslationPreferences(EmittingPreferenceStore()),
        engines,
        FakeGlossaryRepository(),
        mockk(relaxed = true),
        FakeSpellings(),
    )
    return SettingsTranslationModel(planning, engines, subjects = emptyList(), queue = mockk(relaxed = true))
}
