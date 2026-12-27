package reikai.domain.translate

import android.content.Context
import androidx.core.app.LocaleManagerCompat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.util.Locale

/** The language the app is shown in, as a language code with no region. */
fun interface AppLanguage {
    fun code(): String
}

/**
 * Read from where the app's language is stored, not from [Locale.getDefault] alone: below Android 13 that is the
 * phone's language until a screen opens, so work started in the background would translate into the wrong one.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class StoredAppLanguage(private val context: Context) : AppLanguage {
    override fun code(): String =
        (LocaleManagerCompat.getApplicationLocales(context)[0] ?: Locale.getDefault()).language
}
