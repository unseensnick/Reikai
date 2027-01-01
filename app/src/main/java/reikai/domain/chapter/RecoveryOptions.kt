package reikai.domain.chapter

import android.content.Context
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.notify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import mihon.core.metro.AppCoroutineScope
import reikai.data.notification.mainActivityPendingIntent
import reikai.domain.entry.EntryId
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import mihon.icons.materialsymbols.R as MaterialSymbolsR

@Inject
@SingleIn(AppScope::class)
class RecoveryOptions(
    private val preferences: RecoveryPreferences,
    private val base: BasePreferences,
    private val library: ReikaiLibraryPreferences,
    private val context: Context,
    @AppCoroutineScope private val scope: CoroutineScope,
) {
    private val digest = RecoveryDigest()

    fun days() = preferences.days()

    fun reviewMoves() = preferences.reviewMoves()

    internal fun held(type: StoredType, owner: Long): List<HeldMove> = preferences.held(type, owner)

    internal fun hold(type: StoredType, owner: Long, settled: Set<Long>, waiting: List<HeldMove>) =
        preferences.hold(type, owner, settled, waiting)

    internal suspend fun read(entry: EntryId?) = withIOContext { preferences.read(entry) }

    internal suspend fun save(entry: EntryId?, choices: RecoveryChoices) = withIOContext {
        preferences.save(entry, choices)
    }

    private fun allowed(entry: EntryId) =
        preferences.alerts(entry, base.incognitoMode.get(), library.shownContent.get())

    // Called after commit, only for changes. No title, chapter name or source address reaches the notification.
    fun notify(type: StoredType, owner: Long, retained: Int, disputed: Int, moved: Int) {
        if (retained <= 0 && disputed <= 0 && moved <= 0) return
        val entry = EntryId.of(type, owner)
        val events = buildSet {
            if (retained > 0) add(RecoveryAlert.UNAVAILABLE)
            if (disputed > 0) add(RecoveryAlert.DISPUTED)
            if (moved > 0) add(RecoveryAlert.REPAIRED)
        }.intersect(allowed(entry))
        if (!digest.add(entry, events, SystemClock.elapsedRealtime())) return
        scope.launchIO {
            delay(2_000)
            val summary = digest.summary(::allowed)
            if (summary.isEmpty() || !NotificationManagerCompat.from(context).areNotificationsEnabled()) return@launchIO
            val text = summary.entries.joinToString(" · ") { (event, count) ->
                val label = when (event) {
                    RecoveryAlert.UNAVAILABLE -> MR.strings.recovery_alert_unavailable
                    RecoveryAlert.DISPUTED -> MR.strings.recovery_alert_disputed
                    RecoveryAlert.REPAIRED -> MR.strings.recovery_alert_repaired
                }
                context.stringResource(label, count)
            }
            context.notify(Notifications.ID_CHAPTER_RECOVERY, Notifications.CHANNEL_LIBRARY_PROGRESS) {
                setSmallIcon(MaterialSymbolsR.drawable.rounded_refresh)
                setContentTitle(context.stringResource(MR.strings.recovery_alert_titles))
                setContentText(text)
                setStyle(NotificationCompat.BigTextStyle().bigText(text))
                setContentIntent(mainActivityPendingIntent(context, OPEN_RECOVERY))
                setOnlyAlertOnce(true)
                setSilent(true)
                setAutoCancel(true)
                setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            }
        }
    }

    companion object {
        const val OPEN_RECOVERY = "reikai.OPEN_CHAPTER_RECOVERY"
    }
}

/** Count titles once per event, even when refresh retries happen or two workers finish together. */
internal class RecoveryDigest {
    private val entries = mutableMapOf<EntryId, Set<RecoveryAlert>>()
    private var lastChange = 0L
    private var scheduled = false

    @Synchronized
    fun add(entry: EntryId, events: Set<RecoveryAlert>, now: Long): Boolean {
        if (events.isEmpty()) return false
        if (now - lastChange >= 15 * 60_000L) entries.clear()
        val existing = entries[entry].orEmpty()
        if (existing.containsAll(events)) return false
        entries[entry] = existing + events
        lastChange = now
        if (scheduled) return false
        scheduled = true
        return true
    }

    fun summary(allowed: (EntryId) -> Set<RecoveryAlert>): Map<RecoveryAlert, Int> {
        val snapshot = synchronized(this) {
            scheduled = false
            entries.toMap()
        }
        val counts = mutableMapOf<RecoveryAlert, Int>()
        for ((entry, events) in snapshot) {
            val enabled = allowed(entry)
            for (event in events) {
                if (event in enabled) counts[event] = counts.getOrDefault(event, 0) + 1
            }
        }
        return counts
    }
}
