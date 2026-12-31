package tv.own.owntv.features.merged

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.model.MediaType

class CategoryMergerTest {
    private fun cat(id: Long, sourceId: Long, name: String, type: MediaType = MediaType.SERIES) =
        CategoryEntity(id = id, sourceId = sourceId, name = name, mediaType = type, remoteId = "$id")

    @Test
    fun mergesArabicSeriesAcrossPlaylists() {
        val cats = listOf(
            cat(1, 1, "|AR| مسلسلات عربية"),
            cat(2, 2, "AR - مسلسلات عربى HD"),
            cat(3, 3, "Arabic Series 4K"),
        )
        val merged = CategoryMerger.merge(cats, isSeriesSection = true)
        assertEquals(1, merged.size)
        assertEquals("مسلسلات عربي", merged[0].title)
        assertEquals(listOf(1L, 2L, 3L), merged[0].categoryIds)
        assertEquals(3, merged[0].playlistCount)
    }

    @Test
    fun mergesYearBucketsAndFrenchSeries() {
        val cats = listOf(
            cat(10, 1, "مسلسلات 2026 HD"),
            cat(11, 2, "|VIP| Series 2026"),
            cat(20, 1, "|FR| Séries"),
            cat(21, 2, "French Series HD"),
            cat(30, 1, "رمضان 2026"),
            cat(31, 2, "|AR| مسلسلات رمضان 2026"),
        )
        val merged = CategoryMerger.merge(cats, isSeriesSection = true)
        assertEquals(3, merged.size)
        assertTrue(merged.any { it.title == "رمضان 2026" && it.categoryIds == listOf(30L, 31L) })
        assertTrue(merged.any { it.title == "مسلسلات 2026" && it.categoryIds == listOf(10L, 11L) })
        assertTrue(merged.any { it.title == "مسلسلات فرنسي" && it.categoryIds == listOf(20L, 21L) })
    }

    @Test
    fun mergesLiveSportsAndPreservesUniqueCategories() {
        val cats = listOf(
            cat(1, 1, "|AR| beIN Sports 4K", MediaType.LIVE),
            cat(2, 2, "beIN SPORTS HD", MediaType.LIVE),
            cat(3, 1, "My Special Unique Channel Group", MediaType.LIVE),
        )
        val merged = CategoryMerger.merge(cats)
        assertEquals(2, merged.size)
        assertTrue(merged.any { it.title == "beIN Sports" && it.playlistCount == 2 })
        assertTrue(merged.any { it.categoryIds == listOf(3L) })
    }
}
