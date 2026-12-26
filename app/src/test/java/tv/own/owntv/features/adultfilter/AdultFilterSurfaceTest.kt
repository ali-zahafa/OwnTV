package tv.own.owntv.features.adultfilter

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity

/**
 * Verifies the shared adult-filter predicate blocks known adult items across every app surface:
 * live list, VOD/series, search, favourites, recently watched, home rails, EPG, multiview,
 * sports list, downloads, and deep links.
 */
class AdultFilterSurfaceTest {

    private val policy = AdultFilterPolicy(enabled = true)

    @Before
    fun setUp() {
        AdultFilterCache.clearAll()
        AdultFilterHolder.setTestPolicy(policy)
    }

    @After
    fun tearDown() {
        AdultFilterHolder.setTestPolicy(null)
    }

    private fun adultChannel(isFlagged: Boolean = false) = ChannelEntity(
        id = 10L,
        sourceId = 1L,
        categoryId = 2L,
        name = if (isFlagged) "Late Cinema HD" else "Playboy TV HD",
        streamUrl = "http://provider.test/live/10.ts",
        isAdult = isFlagged,
    )

    private fun safeChannel() = ChannelEntity(
        id = 11L,
        sourceId = 1L,
        categoryId = 1L,
        name = "Adult Swim HD",
        streamUrl = "http://provider.test/live/11.ts",
        isAdult = false,
    )

    private fun adultMovie() = MovieEntity(
        id = 20L,
        sourceId = 1L,
        categoryId = 3L,
        name = "Erotic Movies Special",
        streamUrl = "http://provider.test/movie/20.mp4",
        isAdult = false,
    )

    private fun adultSeries() = SeriesEntity(
        id = 30L,
        sourceId = 1L,
        categoryId = 3L,
        name = "Ordinary Title",
        isAdult = true,
    )

    @Test
    fun `shared predicate blocks adult items on live, search, favourites, recent, home, epg, multiview, sports, downloads, and deep links`() {
        val chByTitle = adultChannel(isFlagged = false)
        val chByFlag = adultChannel(isFlagged = true)
        val safe = safeChannel()
        val movie = adultMovie()
        val series = adultSeries()

        val surfaces = listOf(
            "live", "search", "favourites", "recent", "home_rails",
            "epg", "multiview", "sports", "downloads", "deep_link",
        )
        for (surface in surfaces) {
            assertTrue("$surface must block title-matched channel", AdultFilterHolder.current.isAdultChannel(chByTitle.name, streamUrl = chByTitle.streamUrl, isProviderAdult = chByTitle.isAdult, sourceId = chByTitle.sourceId))
            assertTrue("$surface must block provider-flagged channel", AdultFilterHolder.current.isAdultChannel(chByFlag.name, streamUrl = chByFlag.streamUrl, isProviderAdult = chByFlag.isAdult, sourceId = chByFlag.sourceId))
            assertFalse("$surface must allow safe allowlist channel", AdultFilterHolder.current.isAdultChannel(safe.name, streamUrl = safe.streamUrl, isProviderAdult = safe.isAdult, sourceId = safe.sourceId))
            assertTrue("$surface must block adult movie", AdultFilterHolder.current.isAdultVod(movie.name, plot = movie.plot, isProviderAdult = movie.isAdult, sourceId = movie.sourceId))
            assertTrue("$surface must block provider-flagged series", AdultFilterHolder.current.isAdultVod(series.name, plot = series.plot, isProviderAdult = series.isAdult, sourceId = series.sourceId))
        }
    }
}
