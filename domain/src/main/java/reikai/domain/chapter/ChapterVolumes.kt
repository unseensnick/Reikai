package reikai.domain.chapter

import tachiyomi.domain.chapter.service.ChapterRecognition

/**
 * The volume number [name] states ("Vol 02", "Volume 3", "v4"), read as the chapter recognizer reads one. A note that a
 * season ends with the chapter, as in "Chapter 45 (Season 1 End)", states none: another upload leaves it out.
 */
fun volumeNumberIn(name: String): Double? {
    val lower = name.lowercase()
    return ChapterRecognition.volume.findAll(lower).firstOrNull { !seasonEnd.matchesAt(lower, it.range.first) }
        ?.groupValues?.get(1)?.toDoubleOrNull()
}

// Only as a closing note, since "Season 2 Final Episode 12" names its season
private val seasonEnd = Regex("""(?<=.)season *[0-9]+ +(?:end|ending|finale|final)[^\p{L}\p{N}]*$""")

/**
 * [this] as runs of one volume each, in list order, or null where volumes cannot head the list: fewer
 * than two volumes, a chapter with none, or a volume whose chapters the sort has parted.
 */
fun <T> List<T>.volumeRuns(volumeOf: (T) -> String?): List<Pair<String, List<T>>>? {
    val runs = mutableListOf<Pair<String, MutableList<T>>>()
    for (chapter in this) {
        val volume = volumeOf(chapter) ?: return null
        if (runs.lastOrNull()?.first ==
            volume
        ) {
            runs.last().second += chapter
        } else {
            runs += volume to mutableListOf(chapter)
        }
    }
    return runs.takeIf { it.size > 1 && it.size == it.distinctBy { run -> run.first }.size }
}
