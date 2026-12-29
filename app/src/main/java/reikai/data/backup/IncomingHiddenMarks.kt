package reikai.data.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.library.StoredType
import reikai.util.runCatchingCancellable

// A live address can carry aliases even in the ordinary chapter list. Field 16 is a scalar
// on novels, so reading the manga projection on a novel would reject a valid backup.
private interface HiddenReleaseFields {
    val source: Any
    val chapters: List<ReservedChapter>
    val separate: List<ReservedChapter>
    val activity: List<ReservedActivity>
}

@Serializable
private class HiddenMangaFields(
    @ProtoNumber(1) override val source: Long,
    @ProtoNumber(16) override val chapters: List<ReservedChapter> = emptyList(),
    @ProtoNumber(712) override val separate: List<ReservedChapter> = emptyList(),
    @ProtoNumber(713) override val activity: List<ReservedActivity> = emptyList(),
) : HiddenReleaseFields

@Serializable
private class HiddenNovelFields(
    @ProtoNumber(1) override val source: String,
    @ProtoNumber(20) override val chapters: List<ReservedChapter> = emptyList(),
    @ProtoNumber(712) override val separate: List<ReservedChapter> = emptyList(),
    @ProtoNumber(713) override val activity: List<ReservedActivity> = emptyList(),
) : HiddenReleaseFields

@Serializable
private class ReservedChapter(
    @ProtoNumber(1) val url: String,
    @ProtoNumber(703) val release: ReleaseAliases? = null,
)

@Serializable
private class ReleaseAliases(
    @ProtoNumber(2) val unavailableAt: Long? = null,
    @ProtoNumber(6) val aliases: List<String> = emptyList(),
    @ProtoNumber(8) val unsafe: Boolean = false,
)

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
                StoredType.MANGA -> parser.decodeFromByteArray(HiddenMangaFields.serializer(), data)
                StoredType.NOVELS -> parser.decodeFromByteArray(HiddenNovelFields.serializer(), data)
            }
        }.getOrElse {
            addresses.keys = null
            return
        }
        val source = row.source.toString()
        fun reserve(chapter: ReservedChapter, separate: Boolean) {
            if (separate || chapter.release?.unsafe == true || chapter.release?.unavailableAt != null) {
                addresses.add(source, chapter.url)
            }
            chapter.release?.aliases?.forEach { addresses.add(source, it) }
        }
        for (chapter in row.chapters) reserve(chapter, separate = false)
        for (chapter in row.separate) reserve(chapter, separate = true)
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
