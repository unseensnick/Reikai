package reikai.presentation.translate

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import mihon.core.navigation.LocalNavigator
import reikai.translate.engine.EngineService
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

/** What each engine is sent and where, with its terms; reached from Settings -> Translation and the licences. */
@Serializable
data object AboutTranslationRoute : NavKey

// no ViewModel: pure UI, no async state.
@Composable
fun AboutTranslationScreen() {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    // A build without Google's on-device code lists no engine it does not have
    val services = remember {
        val leftOut = context.appGraph.translationEngines.leftOut
        EngineService.entries.filter { it.engineId !in leftOut }
    }
    Scaffold(
        topBar = { scrollBehavior ->
            AppBar(
                title = stringResource(MR.strings.about_translation),
                navigateUp = navigator::pop,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { contentPadding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
            item(key = "notes") {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(
                        stringResource(MR.strings.about_translation_wrong),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        stringResource(MR.strings.about_translation_rights),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
            item(key = "engines") { PreferenceGroupHeader(stringResource(MR.strings.about_translation_engines)) }
            items(services, key = { it.name }) { EngineServiceRow(it) }
        }
    }
}

@Composable
private fun EngineServiceRow(service: EngineService) {
    val uri = LocalUriHandler.current
    Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)) {
        Text(service.title, style = MaterialTheme.typography.titleMedium)
        Text(
            service.sentTo?.let { stringResource(service.sent, it) } ?: stringResource(service.sent),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row {
            service.terms?.let {
                TextButton(onClick = { uri.openUri(it) }) { Text(stringResource(MR.strings.engine_terms)) }
            }
            service.privacy?.let {
                TextButton(onClick = { uri.openUri(it) }) { Text(stringResource(MR.strings.privacy_policy)) }
            }
        }
    }
}
