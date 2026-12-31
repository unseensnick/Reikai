package reikai.data.recovery

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import reikai.domain.recovery.RecoveryPurge

@BindingContainer
@ContributesTo(AppScope::class)
object RecoveryBindings {
    @Provides
    fun purge(context: Context): RecoveryPurge = DatabaseRecovery.get(context)
}
