package reikai.translate

import kotlinx.serialization.Serializable
import reikai.data.translate.FilePlace
import reikai.domain.chapter.compatibleReleaseNames

/**
 * Where the files of the chapter at a link stand ([address]), said at [at]. [gone] names a chapter its source has
 * removed, so that another put at the link since is not taken for it.
 */
@Serializable
data class FileLink(val address: String, val at: Long = 0, val gone: String? = null) {
    fun saysAs(other: FileLink) = address == other.address && gone == other.gone
}

/**
 * What the lists of every device say together: of each link and of each address the newest entry alone counts. [own] is
 * what this device said itself and nothing newer replaced.
 */
class FileLinks(
    val current: Map<String, FileLink> = emptyMap(),
    val own: Map<String, FileLink> = emptyMap(),
    val newest: Long = 0,
) {
    private val holders = current.entries.associate { it.value.address to it.key }

    /** Whether no list mentions [url] or [address]. */
    fun isSilentOn(url: String, address: String) =
        listOf(url, address).none { it in current || it in holders }

    /** Whether this device said last whose files [address] keeps. */
    fun isOwn(address: String) = holders[address] in own

    /** Whether another link's chapter keeps its files at [address]. */
    fun isAnothers(address: String, url: String) = (holders[address] ?: url) != url

    companion object {
        fun of(files: Map<String, Map<String, FileLink>>, own: String): FileLinks {
            // A time no clock tells would outlive every later entry
            val all = files.flatMap { (file, links) -> links.entries.map { file to it } }
                .filter { (_, entry) -> entry.value.at in 0..Long.MAX_VALUE / 2 }
                .sortedWith(
                    compareByDescending<Pair<String, Map.Entry<String, FileLink>>> { it.second.value.at }
                        .thenBy { it.first },
                )
            val current = LinkedHashMap<String, FileLink>()
            val mine = HashMap<String, FileLink>()
            val seen = HashSet<String>()
            val taken = HashSet<String>()
            for ((file, entry) in all) {
                val (url, link) = entry
                if (!seen.add(url) || !taken.add(link.address)) continue
                current[url] = link
                if (file == own) mine[url] = link
            }
            return FileLinks(current, mine, all.firstOrNull()?.second?.value?.at ?: 0)
        }
    }
}

/** Who holds each link: its listed chapter, else the one its source removed last. */
private fun List<FilePlace>.holders(): Map<String, FilePlace> =
    sortedWith(compareBy({ it.live }, { it.id })).associateBy { it.url }

private fun FilePlace.said(live: Boolean = this.live) = FileLink(address, gone = name.takeUnless { live })

// The chapter at [url] went on to another link. An older one's files may still stand there, which are not the next one's
private fun left(url: String) = FileLink(address = "left:$url", gone = "\u0000")

/**
 * What this device has to say after a change took [before] to [after]. A link that changed hands is always told where any
 * list speaks of it. What was so before is told only where no list does, or where this device spoke last: another may
 * have heard of a change since.
 */
fun linksToKeep(before: List<FilePlace>, after: List<FilePlace>, listed: FileLinks): Map<String, FileLink> {
    val then = before.holders()
    val now = after.holders()
    val rows = after.mapTo(HashSet()) { it.id }
    // A row deleted leaves its files, which are no one else's. Another device may already say who came there since
    val vacant = then.filter { (url, place) ->
        url !in now && (listed.current[url]?.address ?: place.address) == place.address
    }
        .mapValues { (url, place) -> if (place.id in rows) left(url) else place.said(live = false) }
    return (vacant + now.mapValues { it.value.said() }).filter { (url, said) ->
        val isPlain = said.address == url && said.gone == null
        val isChanged = then[url]?.takeIf { it.id == now[url]?.id }?.said()?.saysAs(said) != true
        when {
            listed.current[url]?.saysAs(said) == true -> false
            listed.isSilentOn(url, said.address) -> !isPlain
            else -> isChanged || listed.isOwn(said.address) ||
                (url in listed.own && !listed.isAnothers(said.address, url))
        }
    }
}

/**
 * The addresses the chapters just [created] take, by what is [listed]; the device's [known] ones keep theirs. A new
 * chapter at a link whose files are another's gets one of its own from [separate]. [late] when chapters were added a while
 * ago, with no list to read then: one translated since keeps what it has. [isEmpty] tells an address nothing is kept at.
 */
fun addressesToTake(
    created: List<FilePlace>,
    known: List<FilePlace>,
    listed: FileLinks,
    late: Boolean,
    isEmpty: (String) -> Boolean,
    separate: () -> String,
): Map<FilePlace, String> {
    val taken = known.mapTo(HashSet()) { it.address }
    return created.mapNotNull { place ->
        // One a backup brought, or one given at its insert that something was kept at since
        val given = place.at
        if (given != null && (!GENERATED.matches(given) || !isEmpty(given))) return@mapNotNull null
        val link = listed.current[place.url]
        val isOther = link?.gone?.let { !compatibleReleaseNames(it, place.name, corrected = false) } == true
        val another = listed.isAnothers(place.url, place.url) || place.url in taken
        val address = when {
            link != null && !isOther && link.address !in taken -> link.address
            given == null && (isOther || another) -> separate()
            else -> return@mapNotNull null
        }
        val isKept = late && given == null && !another && !isEmpty(place.url)
        (place to address).takeUnless { isKept || address == place.address }
    }.toMap()
}

// As the database gives one to a chapter inserted where another's files stand
private val GENERATED = Regex("r:[0-9a-f]{32}")
