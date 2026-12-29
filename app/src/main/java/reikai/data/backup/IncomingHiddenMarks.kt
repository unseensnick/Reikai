package reikai.data.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.library.StoredType
import reikai.util.runCatchingCancellable

// writeReleases puts every disputed address in 712. Skip the ordinary chapter lists and
// the sessions carried by 713. PreferenceRestorerTest pins the fields against both writers.
@Serializable
private class HiddenReleaseFields<S>(
    @ProtoNumber(1) val source: S,
    @ProtoNumber(712) val separate: List<ReservedChapter> = emptyList(),
    @ProtoNumber(713) val activity: List<ReservedActivity> = emptyList(),
)

@Serializable
private class ReservedChapter(
    @ProtoNumber(1) val url: String,
    @ProtoNumber(703) val release: ReleaseAliases? = null,
)

@Serializable
private class ReleaseAliases(@ProtoNumber(6) val aliases: List<String> = emptyList())

@Serializable
private class ReservedActivity(
    @ProtoNumber(2) val url: String,
    @ProtoNumber(7) val unsafe: Boolean = false,
)

/** The file can put settings after the library. Keep only disputed keys until settings restore. */
class IncomingHiddenMarks {
    private val byType = StoredType.entries.associateWith { Addresses() }

    internal fun read(type: StoredType, parser: ProtoBuf, data: ByteArray) {
        val addresses = byType.getValue(type)
        if (addresses.keys == null) return
        val row = runCatchingCancellable {
            when (type) {
                StoredType.MANGA -> parser.decodeFromByteArray(HiddenReleaseFields.serializer(Long.serializer()), data)
                StoredType.NOVELS -> parser.decodeFromByteArray(
                    HiddenReleaseFields.serializer(String.serializer()),
                    data,
                )
            }
        }.getOrElse {
            addresses.keys = null
            return
        }
        val source = row.source.toString()
        for (chapter in row.separate) {
            addresses.add(source, chapter.url)
            chapter.release?.aliases?.forEach { addresses.add(source, it) }
        }
        for (activity in row.activity) if (activity.unsafe) addresses.add(source, activity.url)
    }

    // Null skips and reports just this setting if the evidence is unreadable or too large.
    internal fun reserved(type: StoredType): Set<String>? = byType.getValue(type).keys

    private class Addresses {
        var keys: MutableSet<String>? = hashSetOf()
        private var remaining = 2 * 1024 * 1024

        fun add(source: String, url: String) {
            val current = keys ?: return
            // Charge a minimum per key so a file full of short aliases is bounded too.
            val cost = source.length + url.length + 64
            if (cost > remaining) {
                keys = null
            } else if (current.add(hiddenChapterKey(source, url))) {
                remaining -= cost
            }
        }
    }
}
