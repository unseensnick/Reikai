package reikai.presentation.recovery

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.theme.TachiyomiTheme
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.system.startActivityOrToast
import kotlinx.coroutines.launch
import reikai.data.recovery.DatabaseRecovery
import reikai.data.recovery.RecoveryChoice
import reikai.data.recovery.RecoveryIssue
import reikai.data.recovery.RecoveryStartup
import reikai.data.recovery.scheduleRecoveryExpiry
import reikai.util.runCatchingCancellable
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.text.DateFormat
import java.util.Date

// No injected screen model. The library and its repositories may be unavailable here.
class RecoveryActivity : BaseActivity() {
    init {
        registerSecureActivity(this)
    }

    private val recovery by lazy { DatabaseRecovery.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val startup = !RecoveryStartup.isReady ||
            (savedInstanceState?.getBoolean(STARTUP) ?: intent.getBooleanExtra(RecoveryStartup.STARTUP, false))
        launchedForStartup = startup
        setContent {
            TachiyomiTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text(
                            stringResource(MR.strings.database_recovery),
                            style = MaterialTheme.typography.headlineMedium,
                        )
                        if (startup) Startup() else Preferences()
                    }
                }
            }
        }
    }

    private var launchedForStartup = false

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STARTUP, launchedForStartup)
        super.onSaveInstanceState(outState)
    }

    @Composable
    private fun Startup() {
        val state by RecoveryStartup.state.collectAsState()
        when (val current = state) {
            RecoveryStartup.State.Preparing -> {
                CircularProgressIndicator()
                Text(stringResource(MR.strings.recovery_wait))
            }
            RecoveryStartup.State.Ready -> LaunchedEffect(Unit) {
                startActivity(RecoveryStartup.resumeIntent(this@RecoveryActivity))
                finish()
            }
            is RecoveryStartup.State.Blocked -> Blocked(current.issue)
        }
    }

    private fun decide(choice: RecoveryChoice) {
        recovery.choose(choice)
        RecoveryStartup.retry()
    }

    @Composable
    private fun Blocked(issue: RecoveryIssue) {
        Details()
        when (issue) {
            RecoveryIssue.Failure -> {
                Text(stringResource(MR.strings.recovery_failure))
                Button(onClick = RecoveryStartup::retry) { Text(stringResource(MR.strings.action_retry)) }
                if (recovery.point != null) Restore()
            }
            RecoveryIssue.NewerDatabase -> Text(stringResource(MR.strings.recovery_newer_database))
            RecoveryIssue.UpgradeFailed -> Text(stringResource(MR.strings.recovery_bad_upgrade))
            RecoveryIssue.Review -> {
                Restore()
                Cancel()
            }
            RecoveryIssue.Damaged -> {
                Text(stringResource(MR.strings.recovery_damaged))
                Button(onClick = { decide(RecoveryChoice.RESTORE_DAMAGED) }) {
                    Text(stringResource(MR.strings.action_restore))
                }
                Cancel()
            }
            RecoveryIssue.PendingMove -> {
                Text(stringResource(MR.strings.recovery_pending_move))
                Cancel()
            }
            RecoveryIssue.FileConflict -> {
                Text(stringResource(MR.strings.recovery_file_conflict))
                Cancel()
            }
            RecoveryIssue.Replace -> {
                Text(stringResource(MR.strings.recovery_replace_prompt))
                Button(onClick = {
                    decide(RecoveryChoice.REPLACE)
                }) { Text(stringResource(MR.strings.recovery_replace)) }
                Skip()
            }
            is RecoveryIssue.Storage -> {
                val message = if (issue.canSkip) MR.strings.recovery_copy_space else MR.strings.recovery_space
                Text(stringResource(message, Formatter.formatFileSize(this, issue.required)))
                Button(onClick = { startActivityOrToast(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) }) {
                    Text(stringResource(MR.strings.recovery_manage_storage))
                }
                TextButton(onClick = RecoveryStartup::retry) { Text(stringResource(MR.strings.action_retry)) }
                if (issue.canSkip) Skip()
            }
        }
    }

    @Composable
    private fun Restore() {
        Text(stringResource(MR.strings.recovery_restore_warning))
        Button(onClick = { decide(RecoveryChoice.RESTORE) }) { Text(stringResource(MR.strings.action_restore)) }
    }

    @Composable
    private fun Cancel() {
        TextButton(onClick = { decide(RecoveryChoice.CANCEL) }) { Text(stringResource(MR.strings.action_cancel)) }
    }

    @Composable
    private fun Skip() {
        TextButton(onClick = { decide(RecoveryChoice.SKIP) }) { Text(stringResource(MR.strings.recovery_skip)) }
    }

    @Composable
    private fun Details() {
        val point = recovery.point ?: return
        val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        Text(
            stringResource(
                MR.strings.recovery_point_details,
                format.format(Date(point.created)),
                Formatter.formatFileSize(this, point.bytes),
                format.format(Date(point.created + recovery.days * 86_400_000L)),
            ),
        )
    }

    @Composable
    private fun Preferences() {
        val scope = rememberCoroutineScope()
        var days by remember { mutableStateOf(recovery.days) }
        var point by remember { mutableStateOf(recovery.point) }
        var cleanup by remember { mutableStateOf(recovery.hasCopy()) }
        var busy by remember { mutableStateOf(false) }
        var confirmation by remember { mutableStateOf<Int?>(null) }
        var message by rememberSaveable { mutableStateOf<String?>(null) }

        fun change(selection: Int) {
            busy = true
            scope.launch {
                message = runCatchingCancellable {
                    when (selection) {
                        REVIEW -> recovery.reviewOnRestart()
                        DELETE -> check(recovery.purge())
                        else -> recovery.retain(selection)
                    }
                    scheduleRecoveryExpiry(this@RecoveryActivity, recovery)
                    if (selection == REVIEW) getString(MR.strings.recovery_review_pending.resourceId) else null
                }.getOrElse { getString(MR.strings.recovery_failure.resourceId) }
                days = recovery.days
                point = recovery.point
                cleanup = recovery.hasCopy()
                busy = false
            }
        }

        Text(stringResource(MR.strings.recovery_explanation))
        Text(stringResource(MR.strings.recovery_retention), style = MaterialTheme.typography.titleMedium)
        listOf(
            1 to MR.strings.recovery_one_day,
            7 to MR.strings.recovery_seven_days,
            30 to MR.strings.recovery_thirty_days,
        )
            .forEach { (value, label) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.selectable(days == value, !busy, Role.RadioButton) {
                        val created = point?.created
                        if (created != null && created + value * 86_400_000L <= System.currentTimeMillis()) {
                            confirmation = value
                        } else {
                            change(value)
                        }
                    },
                ) {
                    RadioButton(selected = days == value, onClick = null, modifier = Modifier.padding(12.dp))
                    Text(stringResource(label))
                }
            }
        if (point == null && cleanup) {
            Button(onClick = { change(DELETE) }, enabled = !busy) { Text(stringResource(MR.strings.action_retry)) }
        } else if (point == null) {
            Text(stringResource(MR.strings.recovery_not_available))
        } else {
            Details()
            Button(onClick = { confirmation = REVIEW }, enabled = !busy) {
                Text(stringResource(MR.strings.recovery_review))
            }
            TextButton(onClick = { confirmation = DELETE }, enabled = !busy) {
                Text(stringResource(MR.strings.action_delete))
            }
        }
        message?.let { Text(it) }
        confirmation?.let { selection ->
            val prompt = when (selection) {
                DELETE -> MR.strings.recovery_delete
                REVIEW -> MR.strings.recovery_review_next_start
                else -> MR.strings.recovery_expire_prompt
            }
            AlertDialog(
                onDismissRequest = { confirmation = null },
                text = { Text(stringResource(prompt)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmation = null
                        change(selection)
                    }) { Text(stringResource(MR.strings.action_ok)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmation = null }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
    }

    private companion object {
        const val STARTUP = "recovery_startup"
        const val REVIEW = -1
        const val DELETE = -2
    }
}
