package reikai.presentation.details

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.navigation3.runtime.NavKey
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import mihon.core.navigation.LocalNavigator
import reikai.data.novel.tts.NovelTtsSession
import reikai.domain.reader.ChapterProgress
import reikai.navigation.ReaderReturn

/**
 * How the details page at [route] is left, by Back and by its toolbar arrow: to the page below, and for one a
 * chapter link opened ([readerReturn]), back into that chapter too. Back is taken only while the page is on
 * top, so a sheet drawn over it keeps its own. Composed before the page's body, whose own handlers (a
 * selection) then win while they are on.
 */
@Composable
fun rememberDetailsLeave(route: NavKey, readerReturn: ReaderReturn?): () -> Unit {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val leave = remember<() -> Unit>(readerReturn, navigator, context) {
        {
            readerReturn?.let { back ->
                // The reader first, so the page below never shows in between.
                context.startActivity(
                    ReaderActivity.newNovelIntent(
                        context,
                        back.novelId,
                        back.chapterId,
                        back.sourceScoped,
                        // Read aloud carried on while the page was open, and a launch not following it ends it.
                        followSession = NovelTtsSession.isActive(),
                        startPosition = back.position?.let(ChapterProgress::Percent),
                        searchPreview = back.preview,
                    ),
                )
            }
            navigator.pop()
        }
    }
    BackHandler(enabled = readerReturn != null && navigator.current == route, onBack = leave)
    return leave
}
