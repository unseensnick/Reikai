package reikai.novel.install

import android.content.Context
import dev.icerock.moko.resources.StringResource
import kotlinx.serialization.SerializationException
import reikai.domain.novel.LnInstalledPluginMetadata
import reikai.domain.novel.LnSourceIdentity
import reikai.novel.host.loggableUrl
import reikai.util.failureDetails
import reikai.util.firstCause
import reikai.util.rootMessage
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.source.model.SourceNotInstalledException
import tachiyomi.i18n.MR

/**
 * An installed plugin that did not load, so the Extensions list can show it under Not loaded rather
 * than drop it from sight. The novel counterpart of a manga extension's not-loaded reason; plugins
 * are neither signed nor content-rated, so only these reasons can apply.
 */
data class LnPluginLoadFailure(
    val url: String,
    /** Null for a legacy install whose metadata never recorded one. */
    val pluginId: String?,
    val name: String,
    val iconUrl: String?,
    val lang: String?,
    val version: String?,
    /** The chapter stylesheet the registry named, fetched again with the script on a reinstall. */
    val customCssUrl: String?,
    val reason: Reason,
) {
    sealed interface Reason {
        /** The root cause in words, where the reason has one to name. */
        val message: String?

        /** No script is stored and its installed version could not be fetched again, so nothing runs until a reinstall. */
        data class Missing(override val message: String) : Reason

        /** The plugin ran, but what it says about itself could not be read. */
        data object Malformed : Reason {
            override val message: String? = null
        }

        /** Running the plugin threw. Retried on the next load either way. */
        data class Failed(override val message: String, val stackTrace: String) : Reason
    }

    companion object {
        /** What [error] means for the plugin at [url], named from what the app last knew about it. */
        fun of(
            url: String,
            error: Throwable,
            metadata: LnInstalledPluginMetadata?,
            seen: LnSourceIdentity?,
        ): LnPluginLoadFailure {
            val reason = if (error is LnPluginScriptMissingException) {
                Reason.Missing(message = error.rootMessage)
            } else if (error.firstCause { it as? SerializationException } != null) {
                Reason.Malformed
            } else {
                Reason.Failed(message = error.rootMessage, stackTrace = error.failureDetails())
            }
            return LnPluginLoadFailure(
                url = url,
                pluginId = metadata?.pluginId,
                name = pluginName(url, seen),
                iconUrl = metadata?.iconUrl ?: seen?.iconUrl,
                lang = metadata?.lang ?: seen?.lang,
                version = metadata?.version,
                customCssUrl = metadata?.customCssUrl,
                reason = reason,
            )
        }

        /** What to call a plugin in a message: the name it last loaded under, else its script's file name. */
        fun pluginName(url: String, seen: LnSourceIdentity?): String =
            seen?.name ?: url.substringAfterLast('/').substringBeforeLast('.')
    }
}

/** Why the plugin did not load, in the words every screen showing a failed plugin uses. */
val LnPluginLoadFailure.Reason.description: StringResource
    get() = when (this) {
        is LnPluginLoadFailure.Reason.Missing -> MR.strings.ln_plugin_script_missing_message
        LnPluginLoadFailure.Reason.Malformed -> MR.strings.ext_malformed_message
        is LnPluginLoadFailure.Reason.Failed -> MR.strings.ext_load_failed_message
    }

/**
 * Why the plugin behind [sourceId] is installed but not running, its reason and root cause, or null when
 * no load failed for it. Shown where a screen would otherwise call the plugin not installed.
 */
fun Map<String, LnPluginLoadFailure>.describing(sourceId: String, context: Context): String? =
    values.firstOrNull { it.pluginId == sourceId }?.let { failure ->
        listOfNotNull(context.stringResource(failure.reason.description), failure.reason.message).joinToString("\n\n")
    }

/** Why a run with no Retry to offer cannot reach [sourceId]: its plugin's failed load, else that it is not installed. */
fun Map<String, LnPluginLoadFailure>.unreachable(sourceId: String, context: Context): Exception =
    describing(sourceId, context)?.let(::IllegalStateException) ?: SourceNotInstalledException()

/** An installed plugin whose script is not stored and could not be fetched again at its installed version. */
class LnPluginScriptMissingException(url: String, cause: Throwable) :
    Exception("no installed script for ${loggableUrl(url)}", cause)
