package reikai.novel.content

/**
 * Word statistics over a novel's downloaded chapters. [totalChapters] is every chapter in scope, on disk
 * or not; [unreadableChapters] were on disk but could not be read, so they are kept apart from the rest.
 */
data class NovelWordDensity(
    val totalWords: Long,
    val countedChapters: Int,
    val totalChapters: Int,
    val unreadableChapters: Int = 0,
) {
    val notDownloadedChapters: Int
        get() = (totalChapters - countedChapters - unreadableChapters).coerceAtLeast(0)

    val averageWords: Long
        get() = if (countedChapters == 0) 0 else totalWords / countedChapters

    val tier: Long
        get() = densityTier(averageWords)

    companion object {
        private const val TIER_STEP_WORDS = 500L

        fun densityTier(averageWords: Long): Long {
            if (averageWords <= 0) return 1
            return (averageWords - 1) / TIER_STEP_WORDS + 1
        }

        fun tierMinWords(tier: Long): Long = (tier.coerceAtLeast(1) - 1) * TIER_STEP_WORDS + 1

        fun tierMaxWords(tier: Long): Long =
            if (tier > Long.MAX_VALUE / TIER_STEP_WORDS) Long.MAX_VALUE else tier.coerceAtLeast(1) * TIER_STEP_WORDS
    }
}
