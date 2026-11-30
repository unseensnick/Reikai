package eu.kanade.tachiyomi.data.backup.models

import mihon.core.common.extensions.JsonObjectEmpty
import mihon.core.common.extensions.toJsonObject

// Yokai writes an empty memo as zero bytes where Mihon writes "{}", which toJsonObject cannot parse.
internal fun ByteArray.toBackupMemo() = if (isEmpty()) JsonObjectEmpty else toJsonObject()
