package reikai.domain.library

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.presentation.library.normalizeDynamicKey
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.TriState

class TagFilterTest {

    /** Keyed by hand, so it is held to the regex it replaced: case and `[-_\s]+` runs folded, then trimmed. */
    @ParameterizedTest
    @ValueSource(strings = ["Slice_of--Life", "  Action ", "a\t\nb", "a b", "  a", "a  ", "", "-_-", "ÜBER Tag"])
    fun `a tag key folds case and separator runs`(tag: String) {
        tagKey(tag) shouldBe tag.lowercase().replace(Regex("[-_\\s]+"), " ").trim()
    }

    @Test
    fun `an inactive filter keeps every series`() {
        TagFilter().matches(listOf("Action")) shouldBe true
    }

    @Test
    fun `a shown tag keeps a series carrying it in another spelling`() {
        TagFilter(include = setOf("slice of life")).matches(listOf("Slice_of-Life")) shouldBe true
    }

    @Test
    fun `a shown tag drops a series without it`() {
        TagFilter(include = setOf("romance")).matches(listOf("Action")) shouldBe false
    }

    @Test
    fun `shown tags need only one of them by default`() {
        TagFilter(include = setOf("action", "romance")).matches(listOf("Romance")) shouldBe true
    }

    @Test
    fun `shown tags with Require all drop a series missing one`() {
        TagFilter(include = setOf("action", "romance"), includeAll = true).matches(listOf("Romance")) shouldBe false
    }

    @Test
    fun `a hidden tag drops a series carrying it`() {
        TagFilter(exclude = setOf("horror")).matches(listOf("Action", "Horror")) shouldBe false
    }

    @Test
    fun `hidden tags with Hide all keep a series carrying only one`() {
        TagFilter(exclude = setOf("horror", "gore"), excludeAll = true).matches(listOf("Horror")) shouldBe true
    }

    @Test
    fun `hidden tags with Hide all drop a series carrying every one`() {
        TagFilter(exclude = setOf("horror", "gore"), excludeAll = true).matches(listOf("Gore", "Horror")) shouldBe false
    }

    @Test
    fun `a hidden tag wins over a shown one`() {
        TagFilter(include = setOf("action"), exclude = setOf("horror"))
            .matches(listOf("Action", "Horror")) shouldBe false
    }

    @Test
    fun `No tags shown keeps a series whose tags are all blank`() {
        TagFilter(noTags = TriState.ENABLED_IS).matches(listOf(" ", "")) shouldBe true
    }

    @Test
    fun `No tags hidden drops a series without tags`() {
        TagFilter(noTags = TriState.ENABLED_NOT).matches(emptyList()) shouldBe false
    }

    @Test
    fun `choices count each series once per tag, most used first, with the first spelling seen`() {
        tagChoices(listOf(listOf("Action", "action"), listOf("ACTION", "Drama"))) shouldBe listOf(
            TagChoice("action", "Action", 2),
            TagChoice("drama", "Drama", 1),
        )
    }

    @ParameterizedTest
    @CsvSource(
        quoteCharacter = '"',
        value = [
            "slice of life, Slice of Life",
            "MARTIAL ARTS, Martial Arts",
            "boys' love, Boys' Love",
            "the end of an era, The End of an Era",
            "BL, BL",
            "LitRPG, LitRPG",
        ],
    )
    fun `a tag is labelled in title case with minor words and short acronyms kept`(tag: String, label: String) {
        tagChoices(listOf(listOf(tag))).single().label shouldBe label
    }

    /** An alias is stored by its label, so a label keys as its tag does, though ı, ſ and ς capitalise oddly. */
    @ParameterizedTest
    @ValueSource(strings = ["ışık", "ſtar", "ςigma", "MARTIAL ARTS"])
    fun `a tag's label keys as the tag does`(tag: String) {
        tagKey(tagLabel(tag)) shouldBe tagKey(tag)
    }

    @Test
    fun `a tap cycles a tag from shown to hidden to cleared`() {
        val preferences = ReikaiLibraryPreferences(InMemoryPreferenceStore())
        val seen = (1..3).map {
            preferences.cycleTag("action")
            preferences.currentTagFilter().let { it.include to it.exclude }
        }
        seen shouldBe listOf(
            setOf("action") to emptySet(),
            emptySet<String>() to setOf("action"),
            emptySet<String>() to emptySet(),
        )
    }

    @Test
    fun `a tap on a tag an alias reads as cycles the filter stored under its old name`() {
        val preferences = ReikaiLibraryPreferences(InMemoryPreferenceStore())
        preferences.filterTagsInclude.set(setOf("shounen"))
        preferences.tagAliases.set(listOf(TagAlias("Shounen", "Shonen")))

        preferences.cycleTag("shonen")

        preferences.currentTagFilter().let { it.include to it.exclude } shouldBe (emptySet<String>() to setOf("shonen"))
    }

    @Test
    fun `Show only this tag replaces the shown tags and unhides it`() {
        val preferences = ReikaiLibraryPreferences(InMemoryPreferenceStore())
        preferences.filterTagsInclude.set(setOf("drama"))
        preferences.filterTagsExclude.set(setOf("action", "gore"))
        preferences.showOnlyTag("action")
        preferences.currentTagFilter().let { it.include to it.exclude } shouldBe (setOf("action") to setOf("gore"))
    }

    @Test
    fun `a saved filter reads back with every part`() {
        val saved = listOf(
            SavedTagFilter(
                "Mine",
                TagFilter(
                    setOf("action"),
                    setOf("gore"),
                    includeAll = true,
                    excludeAll = true,
                    noTags = TriState.ENABLED_NOT,
                ),
            ),
        )
        decodeJsonList<SavedTagFilter>(encodeJsonList(saved)) shouldBe saved
    }

    @Test
    fun `a filter naming a tag that became an alias reads as its target`() {
        val aliases = TagAliases(listOf(TagAlias("Shounen", "Shonen")))

        TagFilter(include = setOf("shounen"), exclude = setOf("shounen ai")).through(aliases) shouldBe
            TagFilter(include = setOf("shonen"), exclude = setOf("shounen ai"))
    }

    @Test
    fun `saving under a taken name replaces that filter in its place`() {
        val preferences = ReikaiLibraryPreferences(InMemoryPreferenceStore())
        listOf("a" to "x", "b" to "y", "a" to "z").forEach { (name, tag) ->
            preferences.applyTagFilter(TagFilter(include = setOf(tag)))
            preferences.saveTagFilter(name)
        }
        preferences.savedTagFilters.get().map { it.name to it.filter.include } shouldBe
            listOf("a" to setOf("z"), "b" to setOf("y"))
    }

    @Test
    fun `an unreadable saved list reads as empty`() {
        decodeJsonList<SavedTagFilter>("not json") shouldBe emptyList()
    }

    @Test
    fun `Group by tag folds a key the way the tag filter does`() {
        normalizeDynamicKey(" Slice_of--Life ") shouldBe tagKey("slice of life")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("labelledCases")
    fun `a series' tags show through the aliases, once per key, labelled, with the source's spelling`(
        case: String,
        tags: List<String>,
        aliases: List<TagAlias>,
        shown: List<LabelledTag>,
    ) {
        labelledTags(tags, TagAliases(aliases)) shouldBe shown
    }

    /** The series page's Show only sends the label, so it must name the tag the source spelling reads as. */
    @ParameterizedTest
    @ValueSource(strings = ["slice_of-life", "MARTIAL ARTS", "the end of an era", "BL", "Sci-fi", "  a  b "])
    fun `a label keeps its tag's key`(tag: String) {
        tagKey(labelledTags(listOf(tag), TagAliases.NONE).single().label) shouldBe tagKey(tag)
    }

    companion object {
        private val SF = listOf(TagAlias("SF", "Science Fiction"))

        @JvmStatic
        fun labelledCases() = listOf(
            arguments(
                "first spelling wins",
                listOf("Action", "ACTION", "action"),
                emptyList<TagAlias>(),
                listOf(LabelledTag("Action", "Action")),
            ),
            arguments(
                "labelled in title case",
                listOf("MARTIAL ARTS"),
                emptyList<TagAlias>(),
                listOf(LabelledTag("Martial Arts", "MARTIAL ARTS")),
            ),
            arguments(
                "blank dropped",
                listOf("", "-_-", "Drama"),
                emptyList<TagAlias>(),
                listOf(LabelledTag("Drama", "Drama")),
            ),
            arguments(
                "alias shown",
                listOf("SF", "Drama"),
                SF,
                listOf(LabelledTag("Science Fiction", "SF"), LabelledTag("Drama", "Drama")),
            ),
            arguments(
                "alias and target once",
                listOf("Science Fiction", "sf"),
                SF,
                listOf(LabelledTag("Science Fiction", "Science Fiction")),
            ),
        )
    }
}
