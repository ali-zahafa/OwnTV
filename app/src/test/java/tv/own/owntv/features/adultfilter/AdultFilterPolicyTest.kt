package tv.own.owntv.features.adultfilter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.model.MediaType

class AdultFilterPolicyTest {

    private val enabled = AdultFilterPolicy(enabled = true, filterTitles = true)
    private val disabled = AdultFilterPolicy.DISABLED

    @Test
    fun disabledPolicyAllowsEverything() {
        assertFalse(disabled.isAdultCategory("XXX Adults 18+"))
        assertFalse(disabled.isAdultChannel("Brazzers TV HD", "USA", "http://host/xxx/1.ts"))
        assertFalse(disabled.isAdultVod("Hardcore XXX", "Adult Movies", null))
    }

    @Test
    fun blocksMultilingualAndArabicAdultCategories() {
        val adultCategories = listOf(
            "XXX",
            "18+ Adults",
            "+18 VIP",
            "For Adults Only",
            "NSFW Channels",
            "Adultos LAT",
            "Erotik DE",
            "Pour Adultes",
            "قنوات للكبار فقط",
            "أفلام إباحية",
            "سكس 18+",
            "+١٨ بالغين",
            "Для взрослых",
            "成人频道",
            "성인",
            "Yetişkin 18+",
            "Playboy & Hustler",
        )
        adultCategories.forEach { cat ->
            assertTrue("Expected blocked category: $cat", enabled.isAdultCategory(cat))
        }
    }

    @Test
    fun blocksKnownAdultChannelsInsideGeneralCategories() {
        val channels = listOf(
            "Brazzers TV Europe HD" to "VIP Channels",
            "Hustler TV HD" to "USA Entertainment",
            "Blue Hustler" to "Misc",
            "Playboy TV" to "24/7",
            "Dorcel XXX" to "France",
            "Penthouse Gold HD" to "Movies",
            "Redlight HD" to "Italy",
            "Vivid TV" to "Europe",
            "Private TV" to "General",
            "Channel 99" to "General" // handled by URL test below
        )
        channels.dropLast(1).forEach { (name, cat) ->
            assertTrue("Expected blocked channel: $name in $cat", enabled.isAdultChannel(name, cat))
        }
        assertTrue(
            "Expected URL path adult detection",
            enabled.isAdultChannel("VIP Stream 99", "General", "http://server.example/xxx/99.ts"),
        )
    }

    @Test
    fun avoidsCommonFalsePositives() {
        assertFalse(enabled.isAdultCategory("Adult Swim"))
        assertFalse(enabled.isAdultChannel("BBC Essex", "UK Regional"))
        assertFalse(enabled.isAdultChannel("Sussex News", "UK Local"))
        assertFalse(enabled.isAdultVod("Sex and the City", "Comedy Series"))
        assertFalse(enabled.isAdultVod("Sex Education", "Netflix Series"))
        assertFalse(enabled.isAdultChannel("beIN Sports 1 HD", "Sports"))
        assertFalse(enabled.isAdultChannel("MBC 1 HD", "Arabic General"))
        assertFalse(enabled.isAdultChannel("National Geographic", "Documentary"))
    }

    @Test
    fun respectsTitleScanToggle() {
        val categoryOnly = AdultFilterPolicy(enabled = true, filterTitles = false)
        assertTrue(categoryOnly.isAdultChannel("Stream 1", "XXX 18+"))
        assertFalse(categoryOnly.isAdultChannel("Brazzers TV", "General"))
    }

    @Test
    fun blocksCustomKeywordsAcrossCategoriesAndItems() {
        val custom = AdultFilterPolicy(
            enabled = true,
            filterTitles = true,
            customKeywords = setOf("SecretVIP", "قناة سرية"),
        )
        assertTrue(custom.isAdultChannel("My SecretVIP 12", "Misc"))
        assertTrue(custom.isAdultCategory("باقة قناة سرية خاصة"))
        assertTrue(custom.isAdultVod("Some Movie", "General", "Contains secretvip tag"))
        assertFalse(custom.isAdultChannel("BBC News", "News"))
    }

    @Test
    fun addsHiddenCategoryIdsWithoutDroppingExisting() {
        val cats = listOf(
            CategoryEntity(id = 1L, sourceId = 1L, mediaType = MediaType.LIVE, name = "Sports"),
            CategoryEntity(id = 2L, sourceId = 1L, mediaType = MediaType.LIVE, name = "XXX 18+"),
            CategoryEntity(id = 3L, sourceId = 2L, mediaType = MediaType.LIVE, name = "للكبار"),
            CategoryEntity(id = 4L, sourceId = 2L, mediaType = MediaType.LIVE, name = "News"),
        )
        val hidden = enabled.addHiddenCategoryIds(cats, setOf(4L))
        assertEquals(setOf(4L, 2L, 3L), hidden)
    }

    @Test
    fun validatesExactSixDigitPin() {
        assertTrue(AdultFilterStore.isValidSixDigitPin("123456"))
        assertTrue(AdultFilterStore.isValidSixDigitPin("000000"))
        assertFalse(AdultFilterStore.isValidSixDigitPin("12345"))
        assertFalse(AdultFilterStore.isValidSixDigitPin("1234567"))
        assertFalse(AdultFilterStore.isValidSixDigitPin("12345a"))
        assertFalse(AdultFilterStore.isValidSixDigitPin(""))
    }
}
