package reikai.data.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.library.StoredType
import java.util.concurrent.ConcurrentHashMap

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
    @ProtoNumber(1) val key: String = "",
    @ProtoNumber(2) val unavailableAt: Long? = null,
    @ProtoNumber(6) val aliases: List<String> = emptyList(),
    @ProtoNumber(8) val unsafe: Boolean = false,
)

@Serializable
private class ReservedActivity(
    @ProtoNumber(1) val key: String = "",
    @ProtoNumber(2) val url: String,
    @ProtoNumber(7) val unsafe: Boolean = false,
)

/** The file can put settings after the library. Keep only disputed keys until settings restore. */
class IncomingHiddenMarks {
    private val byType = StoredType.entries.associateWith { Addresses() }

    internal fun read(type: StoredType, parser: ProtoBuf, data: ByteArray) {
        val addresses = byType.getValue(type)
        if (addresses.keys == null) return
        val row = runCatching {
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
                val owner = chapter.release?.takeIf { it.unavailableAt != null }?.key
                addresses.add(source, chapter.url, owner)
            }
            chapter.release?.aliases?.forEach { addresses.add(source, it, former = true) }
        }
        for (chapter in row.chapters) reserve(chapter, separate = false)
        for (chapter in row.separate) reserve(chapter, separate = true)
        for (activity in row.activity) {
            if (activity.unsafe) addresses.add(source, activity.url, activity.key, history = true)
        }
    }

    // Null skips and reports just this setting if the evidence is unreadable or too large.
    internal fun reserved(type: StoredType): Set<String>? = byType.getValue(type).keys

    internal fun retained(type: StoredType): Map<String, String> = byType.getValue(type).retained

    /** The hidden marks each type's settings restored, for the ones only the restored library can place. */
    internal val deferred = mutableMapOf<StoredType, Set<String>>()

    /** The addresses at which the settings left the device's own marks. */
    internal val kept = mutableMapOf<StoredType, Set<String>>()

    private val places = StoredType.entries.associateWith { ConcurrentHashMap<String, Set<String>>() }

    /** [links] are one restored series' chapters, the backup's link to the one here. Only hidden ones are kept. */
    internal fun placed(type: StoredType, source: String, links: Map<String, String>) {
        val marks = deferred[type] ?: return
        for ((from, to) in links) {
            val key = hiddenChapterKey(source, from)
            if (key !in marks) continue
            // Two series of one source can share a link, and each keeps the hide
            val _ = places.getValue(type).merge(key, setOf(hiddenChapterKey(source, to))) { a, b -> a + b }
        }
    }

    /**
     * Where each hidden chapter the file ties to one link is here. A link the settings could restore themselves
     * counts only when the chapter has another here, and one another chapter once had always counts.
     */
    internal fun moves(type: StoredType): Map<String, Set<String>> {
        val disputed = reserved(type) ?: return emptyMap()
        val former = byType.getValue(type).former
        return places.getValue(type).filter { (from, to) ->
            from in former || (from !in disputed && to.any { it != from })
        }
    }

    private class Addresses {
        var keys: MutableSet<String>? = hashSetOf()
        val retained = mutableMapOf<String, String>()

        /** Disputed only because another chapter once had them, so a hide there is the chapter listed at it. */
        val former = hashSetOf<String>()

        // Room for about 100,000 links, since a source that moves its site leaves one behind for every chapter
        private var remaining = 16 * 1024 * 1024

        fun add(source: String, url: String, owner: String? = null, history: Boolean = false, former: Boolean = false) {
            val current = keys ?: return
            val address = hiddenChapterKey(source, url)
            if (!former) this.former -= address
            if (address in current) {
                if (!history || retained[address] != owner) retained.remove(address)
                return
            }
            // Charge a minimum per key so a file full of short aliases is bounded too.
            val cost = address.length + (owner?.length ?: 0) + 96
            if (cost > remaining) {
                keys = null
                retained.clear()
                this.former.clear()
            } else {
                current += address
                if (former) this.former += address
                if (!history && !owner.isNullOrBlank()) retained[address] = owner
                remaining -= cost
            }
        }
    }
}
