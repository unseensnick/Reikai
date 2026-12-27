package reikai.presentation.reader

import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** The device is process-wide. Never retain a reader or a dialog in its native callback. */
internal object GpuAvailability {
    private val deviceLost = MutableStateFlow(false)
    val lost = deviceLost.asStateFlow()

    // A stopped activity or a rotation can retire a surface while the device stays healthy.
    fun shouldFallBack(reason: String?) = reason != "no render surface" && reason != "render surface lost"

    suspend fun ready(): Boolean = withContext(Dispatchers.Default) {
        WebGpuRenderer.onDeviceLost = { deviceLost.value = true }
        WebGpuRenderer.isAvailable
    }
}
