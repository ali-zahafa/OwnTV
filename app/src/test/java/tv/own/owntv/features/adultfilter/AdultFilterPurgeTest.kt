package tv.own.owntv.features.adultfilter

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.entity.AdultFilterRow
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.model.MediaType
import java.lang.reflect.Proxy

/**
 * Verifies the one-shot purge removes pre-existing adult rows (by category, title, or provider flag)
 * while preserving innocent/allowlisted content.
 */
class AdultFilterPurgeTest {

    @Test
    fun `purgeAdultRows deletes adult channels, movies, and series while keeping safe rows`() = runBlocking {
        val categories = listOf(
            CategoryEntity(id = 1L, sourceId = 10L, mediaType = MediaType.LIVE, name = "News"),
            CategoryEntity(id = 2L, sourceId = 10L, mediaType = MediaType.LIVE, name = "XXX 18+"),
        )
        val channels = mutableListOf(
            AdultFilterRow(1L, 10L, 1L, "BBC World", isAdult = false),
            AdultFilterRow(2L, 10L, 1L, "Adult Swim HD", isAdult = false),
            AdultFilterRow(3L, 10L, 2L, "Hidden By Folder", isAdult = false),
            AdultFilterRow(4L, 10L, 1L, "Playboy TV", isAdult = false),
            AdultFilterRow(5L, 10L, 1L, "Innocent Name", isAdult = true),
        )
        val movies = mutableListOf(
            AdultFilterRow(10L, 10L, 1L, "Sex and the City", isAdult = false),
            AdultFilterRow(11L, 10L, 1L, "Erotic Movies Night", isAdult = false),
            AdultFilterRow(12L, 10L, 1L, "Flagged Film", isAdult = true),
        )
        val series = mutableListOf(
            AdultFilterRow(20L, 10L, 1L, "Sex Education", isAdult = false),
            AdultFilterRow(21L, 10L, 1L, "للكبار فقط", isAdult = false),
        )

        val categoryDao = fakeDao<CategoryDao> { method, args ->
            when (method) {
                "getAllOnce" -> categories
                "getBySourcesOnce" -> categories.filter { it.sourceId in (args?.get(0) as List<Long>) }
                else -> error("Unexpected CategoryDao call: $method")
            }
        }
        val channelDao = fakeTableDao<ChannelDao>(channels)
        val movieDao = fakeTableDao<MovieDao>(movies)
        val seriesDao = fakeTableDao<SeriesDao>(series)

        val result = AdultFilterStore.purgeAdultRows(
            policy = AdultFilterPolicy(enabled = true),
            categoryDao = categoryDao,
            channelDao = channelDao,
            movieDao = movieDao,
            seriesDao = seriesDao,
        )

        assertEquals(3, result.deletedChannels)
        assertEquals(2, result.deletedMovies)
        assertEquals(1, result.deletedSeries)
        assertEquals(listOf("BBC World", "Adult Swim HD"), channels.map { it.name })
        assertEquals(listOf("Sex and the City"), movies.map { it.name })
        assertEquals(listOf("Sex Education"), series.map { it.name })

        // Verify hidden counter reports remaining/matching counts cleanly
        val stats = AdultFilterStore.countHiddenForSources(
            policy = AdultFilterPolicy(enabled = true),
            sourceIds = listOf(10L),
            categoryDao = categoryDao,
            channelDao = fakeTableDao<ChannelDao>(
                mutableListOf(
                    AdultFilterRow(100L, 10L, 2L, "Adult Ch 1", isAdult = false),
                    AdultFilterRow(101L, 10L, 1L, "News 1", isAdult = false),
                ),
            ),
        )
        assertEquals(1, stats.categories)
        assertEquals(1, stats.channels)
    }

    private inline fun <reified T> fakeTableDao(rows: MutableList<AdultFilterRow>): T =
        fakeDao { method, args ->
            when (method) {
                "scanAdultFilterRows" -> {
                    val afterId = args!![0] as Long
                    val limit = args[1] as Int
                    rows.filter { it.id > afterId }.sortedBy { it.id }.take(limit)
                }
                "scanAdultFilterRowsForSources" -> {
                    val sourceIds = args!![0] as List<Long>
                    val afterId = args[1] as Long
                    val limit = args[2] as Int
                    rows.filter { it.sourceId in sourceIds && it.id > afterId }.sortedBy { it.id }.take(limit)
                }
                "deleteByIds" -> {
                    val ids = (args!![0] as List<Long>).toSet()
                    val before = rows.size
                    rows.removeAll { it.id in ids }
                    before - rows.size
                }
                else -> error("Unexpected DAO call: $method")
            }
        }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> fakeDao(crossinline handler: (String, Array<Any?>?) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            if (method.returnType == Flow::class.java) emptyFlow<Any>()
            else handler(method.name, args)
        } as T
}
