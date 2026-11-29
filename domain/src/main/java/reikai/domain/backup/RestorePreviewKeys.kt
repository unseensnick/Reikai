package reikai.domain.backup

/** How many of a backup's entries are already on the device, by the source and address a restore matches. */
interface RestorePreviewKeys {
    suspend fun mangaOnDevice(source: Long, urls: List<String>): Int

    suspend fun novelsOnDevice(source: String, urls: List<String>): Int
}
