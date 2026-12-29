package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileSectionsTest {

    @Test
    fun namesThatDifferOnlyByANumberFoldTogether() {
        // Shaped like a panel subscription: the members of an auto-select config, single countries and numbered bypass servers.
        val names = listOf(
            "Auto select ( best ) proxy",
            "Auto select ( best ) proxy-2",
            "Auto select ( best ) proxy-5",
            "🇺🇸 United States",
            "🇱🇹 Lithuania",
            " 🇮🇹 Italy",
            "🇳🇱 Netherlands - Torrent ✔",
            "🇸🇴 Bypass № 1 ★",
            "🇸🇴 Bypass № 2 ★",
            "🇸🇴 Bypass № 7",
            "🇸🇴 Bypass № 16 ★",
        )
        val sections = ProfileSections.of(names)
        assertEquals(listOf("Auto select ( best )", null, "🇸🇴 Bypass"), sections.map { it.title })
        assertEquals(listOf(listOf(0, 1, 2), listOf(3, 4, 5, 6), listOf(7, 8, 9, 10)), sections.map { it.members })
        assertTrue(sections[1].allFlags)
        assertEquals(ProfileSections.COUNTRIES, sections[1].key)
    }

    @Test
    fun numberedExitsAndDifferentCitiesStayUnderTheirFlag() {
        val sections = ProfileSections.of(
            listOf(
                "Auto-1", "Auto-2", "Auto-3",
                "🇩🇪 Germany 1", "🇺🇸 Boston", "🇩🇪 Germany 2", "🇯🇵 Japan",
                " 🇺🇸 New York", "🇩🇪 Germany 3",
                "🇸🇴 Bypass № 1", "🇸🇴 Bypass № 2", "🇸🇴 Bypass № 3",
            ),
        )
        assertEquals(listOf("Auto", null, "🇸🇴 Bypass"), sections.map { it.title })
        val countries = sections[1]
        assertEquals(listOf(3, 4, 5, 6, 7, 8), countries.members)
        assertEquals(listOf("de", "us", "jp"), countries.countries.keys.toList())
        assertEquals(listOf(3, 5, 8), countries.countries["de"])
        assertEquals(listOf(4, 7), countries.countries["us"])
        assertEquals(listOf(6), countries.countries["jp"])
    }

    @Test
    fun twoExitsAreEnoughEvenWithoutANumberedSection() {
        val names = listOf("🇩🇪 Berlin", "🇯🇵 Japan", "🇩🇪 Munich")
        val section = ProfileSections.of(names).single()
        assertTrue(section.allFlags)
        assertEquals(listOf(0, 2), section.countries["de"])
        assertTrue(ProfileSections.of(names.take(2)).isEmpty())
        val mixed = ProfileSections.of(names + "Office")
        assertTrue(mixed.first().allFlags)
        assertFalse(mixed.last().allFlags)
        assertEquals(listOf(3), mixed.last().members)
        assertEquals(2, mixed.map { it.key }.distinct().size)
    }

    @Test
    fun bypassAndExitsWithTheSameFlagDoNotMix() {
        val sections = ProfileSections.of(listOf("🇩🇪 Обход № 1", "🇩🇪 Обход № 2", "🇩🇪 Обход № 3", "🇩🇪 Berlin", "🇩🇪 Munich"))
        assertEquals(listOf("🇩🇪 Обход", null), sections.map { it.title })
        assertEquals(listOf(0, 1, 2), sections.first().members)
        assertEquals(listOf(3, 4), sections.last().countries["de"])
    }

    @Test
    fun aSeparatorAfterTheFlagDoesNotTurnBypassIntoAnExit() {
        val sections = ProfileSections.of(listOf("🇩🇪 | Bypass № 1", "🇩🇪 | Bypass № 2", "🇩🇪 | Bypass № 3", "🇩🇪 Berlin", "🇩🇪 Munich"))
        assertEquals(listOf("🇩🇪 | Bypass", null), sections.map { it.title })
        assertEquals(listOf(3, 4), sections.last().countries["de"])
    }

    @Test
    fun otherKeepsItsOwnFoldWhenCountriesAppears() {
        val names = listOf("Pool 1", "Pool 2", "Pool 3", "Office", "🇩🇪 Berlin")
        val other = ProfileSections.of(names).last()
        val split = ProfileSections.of(names + "🇩🇪 Munich")
        assertEquals(other.key, ProfileSections.legacyFold(names, ProfileSections.of(names)))
        assertEquals(other.key, split.single { 3 in it.members }.key)
        assertFalse(other.key == split.single { it.allFlags }.key)
    }

    @Test
    fun aLoneFlaggedBypassDoesNotTakeTheOldCountriesFold() {
        val names = listOf("Pool 1", "Pool 2", "Pool 3", "🇩🇪 Berlin", "🇩🇪 Munich", "🇸🇴 Bypass № 1")
        val sections = ProfileSections.of(names)
        assertEquals(ProfileSections.OTHER, sections.last().key)
        assertEquals(ProfileSections.COUNTRIES, ProfileSections.legacyFold(names, sections))
    }

    @Test
    fun aFoldForBypassAloneDoesNotHidePreviouslyNumberedExits() {
        val names = listOf("🇩🇪 Germany 1", "🇩🇪 Germany 2", "🇩🇪 Germany 3", "🇸🇴 Bypass № 1")
        assertEquals(ProfileSections.OTHER, ProfileSections.legacyFold(names, ProfileSections.of(names)))
        val mixed = names + "🇯🇵 Tokyo"
        assertEquals(ProfileSections.COUNTRIES, ProfileSections.legacyFold(mixed, ProfileSections.of(mixed)))
    }

    @Test
    fun namesThatShareNothingStayFlat() {
        assertTrue(ProfileSections.of(listOf("Germany", "France", "Japan")).isEmpty())
        // Two of a kind are not worth a fold, and a single section would only repeat the group.
        assertTrue(ProfileSections.of(listOf("DE 1", "DE 2", "France")).isEmpty())
        assertTrue(ProfileSections.of(listOf("DE 1", "DE 2", "DE 3")).isEmpty())
        // Without a number, the symbols at the end tell servers apart.
        assertTrue(ProfileSections.of(listOf("France!", "France?", "France", "Japan")).isEmpty())
        assertTrue(ProfileSections.of(listOf("Server 🇩🇪", "Server 🇺🇸", "Server 🇯🇵", "Home")).isEmpty())
    }

    @Test
    fun aTitleFallsBackToTheStemAndTheRestWithoutFlagsIsOther() {
        val sections = ProfileSections.of(listOf("Server-1", "Server-2", "Server-3", "Home"))
        assertEquals(listOf("Server", null), sections.map { it.title })
        assertFalse(sections[1].allFlags)
    }
}
