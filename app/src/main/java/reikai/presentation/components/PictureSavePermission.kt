package reikai.presentation.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import eu.kanade.presentation.util.LEGACY_STORAGE_PERMISSION
import eu.kanade.presentation.util.hasLegacyStoragePermission
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.i18n.MR

/**
 * Runs a picture's save once the app may write to Pictures, which Android 9 and below ask the user for. What the
 * picture viewer's and a reader page's Save go through (mihon 3c394bbce).
 */
@Composable
fun rememberPictureSave(): (save: () -> Unit) -> Unit {
    val context = LocalContext.current
    var waiting by remember { mutableStateOf<(() -> Unit)?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) waiting?.invoke() else context.toast(MR.strings.missing_storage_permission)
        waiting = null
    }
    return { save ->
        if (context.hasLegacyStoragePermission()) {
            save()
        } else {
            waiting = save
            ask.launch(LEGACY_STORAGE_PERMISSION)
        }
    }
}
