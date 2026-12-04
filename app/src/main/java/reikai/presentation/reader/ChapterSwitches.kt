package reikai.presentation.reader

/**
 * Which of the manga reader's overlapping chapter switches may land. Each loads in its own background
 * job, so without this the last to finish won even when stale: a scroll into the next chapter and
 * straight back left the reader on the one it had left. A pick or a step outranks any switch a page
 * asked for before it, and lands while its own ticket is the latest one, so Cancel withdraws it
 * without stopping its fetch. Explicit tickets count apart from page switches, so a scroll never
 * makes a step stale. Main thread only.
 */
internal class ChapterSwitches {

    private var latest = 0L

    /** The chapter a page switch is loading, which later pages are compared against until it ends. */
    private var pendingChapterId: Long? = null
    private var pendingToken = 0L

    /** A token for switching to [chapterId], or null when it is already active or already on its way. */
    fun requestFromPage(chapterId: Long, activeChapterId: Long?): Long? {
        if (chapterId == (pendingChapterId ?: activeChapterId)) return null
        pendingChapterId = chapterId
        pendingToken = ++latest
        return pendingToken
    }

    private var latestExplicit = 0L

    /** A pick or a step, which supersedes every page switch still loading. Returns its ticket. */
    fun beginExplicit(): Long {
        latest++
        pendingChapterId = null
        return ++latestExplicit
    }

    /** A reload of the chapter on screen, which supersedes a pick or step's reporting but no page switch. */
    fun beginReload(): Long = ++latestExplicit

    /** Whether the pick or step holding [ticket] may land and report, because none started or was withdrawn since. */
    fun isLatestExplicit(ticket: Long): Boolean = ticket == latestExplicit

    /** Withdraws the pick or step holding [ticket], unless a newer one already replaced it. Returns whether it did. */
    fun withdraw(ticket: Long): Boolean {
        if (ticket != latestExplicit) return false
        latestExplicit++
        return true
    }

    /** Whether the page switch holding [token] may land, because nothing started after it. */
    fun isLatest(token: Long): Boolean = token == latest

    /** The page switch holding [token] landed, failed or was dropped. A later page decides afresh. */
    fun finish(token: Long) {
        if (token == pendingToken) pendingChapterId = null
    }
}
