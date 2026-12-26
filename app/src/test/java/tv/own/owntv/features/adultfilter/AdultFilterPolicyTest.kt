package tv.own.owntv.features.adultfilter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.model.MediaType

class AdultFilterPolicyTest {

    private val policy = AdultFilterPolicy(enabled = true)

    @Before
    fun resetCache() {
        AdultFilterCache.clearAll()
    }

    @Test
    fun `catches every required adult term across category, channel, and VOD`() {
        val mustCatch = listOf(
            "XXX",
            "X X X",
            "Adult",
            "Adults",
            "Adult 18+",
            "+18",
            "18+",
            "EROTIC",
            "Erotic Movies",
            "Porn",
            "PORNO",
            "Playboy",
            "Hustler TV",
            "Redlight",
            "Adults Only",
            "Adultos",
            "Für Erwachsene",
            "Para Adultos",
            "Adulte",
            "Yetiskin",
            "Rated R",
            "24/7 XXX",
            "VIP Adult",
            "SEX",
            "للكبار",
            "بالغين",
            "إباحي",
            "قنوات اباحية",
            "成人",
            "成年人",
        )
        for (term in mustCatch) {
            assertTrue("Category must catch: $term", policy.isAdultCategory(term))
            assertTrue("Channel must catch: $term", policy.isAdultChannel(term))
            assertTrue("VOD must catch: $term", policy.isAdultVod(term))
        }
    }

    @Test
    fun `never catches allowlist innocent names`() {
        val allowlist = listOf(
            "Adult Swim",
            "Sex and the City",
            "Sex Education",
            "Adulting",
            "Essex",
            "Sussex",
            "Middlesex",
            "Cinema 21",
            "21 Jump Street",
            "Adult Contemporary Music",
            "Fox 18",
            "Plus 18 Club",
        )
        for (safe in allowlist) {
            assertFalse("Category must allow: $safe", policy.isAdultCategory(safe))
            assertFalse("Channel must allow: $safe", policy.isAdultChannel(safe))
            assertFalse("VOD must allow: $safe", policy.isAdultVod(safe))
        }
    }

    @Test
    fun `persisted provider isAdult flag always hides item even with innocent name and folder`() {
        assertTrue(policy.isAdultChannel("Movie Night HD", categoryName = "General", isProviderAdult = true))
        assertTrue(policy.isAdultVod("Sunset Drama", categoryName = "Cinema", isProviderAdult = true))
        assertFalse(AdultFilterPolicy.DISABLED.isAdultChannel("Movie Night HD", isProviderAdult = true))
    }

    @Test
    fun `default policy is enabled and PIN validation enforces exactly 6 digits`() {
        assertTrue(AdultFilterPolicy.DEFAULT_ON.enabled)
        assertTrue(AdultFilterStore.isValidSixDigitPin("123456"))
        assertFalse(AdultFilterStore.isValidSixDigitPin("12345"))
        assertFalse(AdultFilterStore.isValidSixDigitPin("1234567"))
        assertFalse(AdultFilterStore.isValidSixDigitPin("12a456"))
    }

    @Test
    fun `comma separated blocked names CSV parses and enforces whole-word matching`() {
        val blocked = AdultFilterPolicy.parseBlockedNamesCsv("Spicy Net, LateClub , أخبار خاصة، x")
        assertEquals(setOf("Spicy Net", "LateClub", "أخبار خاصة"), blocked)
        val custom = AdultFilterPolicy(enabled = true, customKeywords = blocked)
        assertTrue(custom.isAdultChannel("HD Spicy Net"))
        assertTrue(custom.isAdultVod("LateClub 2026"))
        assertFalse(custom.isAdultChannel("BBC News"))
    }

    @Test
    fun `per-playlist cache stores and invalidates results cleanly`() {
        val sourceId = 42L
        assertEquals(0, AdultFilterCache.sizeFor(sourceId))
        assertTrue(policy.isAdultChannel("Playboy TV", sourceId = sourceId))
        assertFalse(policy.isAdultChannel("BBC One", sourceId = sourceId))
        assertEquals(2, AdultFilterCache.sizeFor(sourceId))
        AdultFilterCache.invalidatePlaylist(sourceId)
        assertEquals(0, AdultFilterCache.sizeFor(sourceId))
    }

    @Test
    fun `addHiddenCategoryIds unions adult categories while keeping safe ones`() {
        val cats = listOf(
            CategoryEntity(id = 1L, sourceId = 1L, mediaType = MediaType.LIVE, name = "Sports HD"),
            CategoryEntity(id = 2L, sourceId = 1L, mediaType = MediaType.LIVE, name = "Adults 18+"),
            CategoryEntity(id = 3L, sourceId = 1L, mediaType = MediaType.LIVE, name = "Adult Swim"),
        )
        val hidden = policy.addHiddenCategoryIds(cats, setOf(99L))
        assertEquals(setOf(99L, 2L), hidden)
    }

    @Test
    fun `allowlist exception does not mask an adjacent explicit adult marker`() {
        assertTrue(policy.isAdultCategory("Adult Swim | XXX"))
        assertTrue(policy.isAdultChannel("Essex | Playboy TV"))
    }
}
