package tv.own.owntv.features.quickmenu

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import tv.own.owntv.R
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.repository.activeProfileSources
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.features.adultfilter.AdultFilterHolder
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageText

/**
 * Shared state for the 3-second remote OK/Enter hold shortcut that opens a side menu
 * matching the current section (Live TV channels, Movies, or Series).
 */
object QuickSideMenuController {
    const val HOLD_MS = 3_000L

    private val _openType = MutableStateFlow<MediaType?>(null)
    val openType: StateFlow<MediaType?> = _openType.asStateFlow()

    @Volatile
    var activeSectionType: MediaType? = null

    fun canTrigger(): Boolean = activeSectionType != null && _openType.value == null

    fun openForActiveSection(): Boolean {
        val type = activeSectionType ?: return false
        if (_openType.value != null) return false
        _openType.value = type
        return true
    }

    fun close() {
        _openType.value = null
    }
}

private enum class QuickPane { CATEGORIES, ITEMS }

private data class QuickItem(
    val id: Long,
    val name: String,
    val channel: ChannelEntity? = null,
    val movie: MovieEntity? = null,
    val series: SeriesEntity? = null,
)

/**
 * Side drawer opened by holding the remote's OK/Center button for 3 seconds:
 * - Main column: categories for Live TV, Movies, or Series (adult-filtered).
 * - Sub column: items in the selected category (adult-filtered).
 * - D-pad Right/Left (direction-aware for RTL/LTR) moves between main & sub lists.
 * - Back: sub list -> main list -> close menu -> normal player Back behavior.
 */
@Composable
fun QuickSideMenuOverlay(
    mediaType: MediaType,
    onPickChannel: (ChannelEntity) -> Unit,
    onPickMovie: (MovieEntity) -> Unit,
    onPickSeries: (SeriesEntity) -> Unit,
    onDismiss: () -> Unit,
    settings: SettingsRepository = koinInject(),
    sourceDao: SourceDao = koinInject(),
    profileDao: ProfileDao = koinInject(),
    categoryDao: CategoryDao = koinInject(),
    channelDao: ChannelDao = koinInject(),
    movieDao: MovieDao = koinInject(),
    seriesDao: SeriesDao = koinInject(),
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val adultPolicy = AdultFilterHolder.current
    var pane by remember { mutableStateOf(QuickPane.CATEGORIES) }
    var categories by remember { mutableStateOf<List<CategoryEntity>>(emptyList()) }
    var selectedCategoryIndex by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf<List<QuickItem>>(emptyList()) }
    var loadingItems by remember { mutableStateOf(false) }

    val firstCategoryFocus = remember { FocusRequester() }
    val firstItemFocus = remember { FocusRequester() }

    LaunchedEffect(mediaType) {
        categories = withContext(Dispatchers.IO) {
            val active = activeProfileSources(settings, sourceDao).first()
            val profile = profileDao.getById(active.profileId)
            val isKids = profile?.isKids == true
            val sourceIds = when (mediaType) {
                MediaType.LIVE -> active.liveSourceIds
                MediaType.MOVIE -> active.movieSourceIds
                MediaType.SERIES -> active.seriesSourceIds
                else -> emptyList()
            }
            if (sourceIds.isEmpty()) return@withContext emptyList()
            categoryDao.observe(sourceIds, mediaType).first().filterNot { cat ->
                adultPolicy.isAdultCategory(cat.name, cat.sourceId) ||
                    (isKids && tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(cat.name))
            }
        }
        selectedCategoryIndex = 0
        runCatching { firstCategoryFocus.requestFocus() }
    }

    val selectedCategory = categories.getOrNull(selectedCategoryIndex)
    LaunchedEffect(selectedCategory?.id, mediaType) {
        val cat = selectedCategory
        if (cat == null) {
            items = emptyList()
            return@LaunchedEffect
        }
        loadingItems = true
        items = withContext(Dispatchers.IO) {
            when (mediaType) {
                MediaType.LIVE -> channelDao.channelsAfterCategory(cat.id, Int.MIN_VALUE, -1L, 300)
                    .filterNot {
                        adultPolicy.isAdultChannel(
                            name = it.name,
                            categoryName = cat.name,
                            streamUrl = it.streamUrl,
                            isProviderAdult = it.isAdult,
                            sourceId = it.sourceId,
                        )
                    }
                    .map { QuickItem(it.id, it.name, channel = it) }
                MediaType.MOVIE -> movieDao.scanAdultFilterRowsForSources(listOf(cat.sourceId), 0L, 600)
                    .filter { it.categoryId == cat.id }
                    .filterNot { adultPolicy.isAdultVod(it.name, cat.name, isProviderAdult = it.isAdult, sourceId = it.sourceId) }
                    .mapNotNull { row -> movieDao.getById(row.id)?.let { m -> QuickItem(m.id, m.name, movie = m) } }
                MediaType.SERIES -> seriesDao.scanAdultFilterRowsForSources(listOf(cat.sourceId), 0L, 600)
                    .filter { it.categoryId == cat.id }
                    .filterNot { adultPolicy.isAdultVod(it.name, cat.name, isProviderAdult = it.isAdult, sourceId = it.sourceId) }
                    .mapNotNull { row -> seriesDao.getSeriesById(row.id)?.let { s -> QuickItem(s.id, s.name, series = s) } }
                else -> emptyList()
            }
        }
        loadingItems = false
    }

    LaunchedEffect(pane, items.size) {
        when (pane) {
            QuickPane.CATEGORIES -> runCatching { firstCategoryFocus.requestFocus() }
            QuickPane.ITEMS -> if (items.isNotEmpty()) runCatching { firstItemFocus.requestFocus() }
        }
    }

    // Back: sub-list -> categories -> close menu
    BackHandler {
        if (pane == QuickPane.ITEMS) {
            pane = QuickPane.CATEGORIES
        } else {
            onDismiss()
        }
    }

    val towardSubKey = if (isRtl) Key.DirectionLeft else Key.DirectionRight
    val towardCatKey = if (isRtl) Key.DirectionRight else Key.DirectionLeft

    val titleRes = when (mediaType) {
        MediaType.LIVE -> R.string.quick_menu_live_title
        MediaType.MOVIE -> R.string.quick_menu_movies_title
        MediaType.SERIES -> R.string.quick_menu_series_title
        else -> R.string.quick_menu_live_title
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.58f))
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    towardSubKey -> {
                        if (pane == QuickPane.CATEGORIES && items.isNotEmpty()) {
                            pane = QuickPane.ITEMS
                            true
                        } else false
                    }
                    towardCatKey -> {
                        if (pane == QuickPane.ITEMS) {
                            pane = QuickPane.CATEGORIES
                            true
                        } else false
                    }
                    else -> false
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier
                .fillMaxHeight()
                .padding(vertical = 24.mpx, horizontal = 20.mpx),
            horizontalArrangement = Arrangement.spacedBy(12.mpx),
        ) {
            // Main column: Categories
            Column(
                modifier = Modifier
                    .width(340.mpx)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(18.mpx))
                    .background(Color(0xEE11151E))
                    .border(1.mpx, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.mpx))
                    .padding(18.mpx),
            ) {
                Text(
                    text = stringResource(titleRes),
                    style = stageText(22, 700),
                    color = StageColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.mpx))
                Text(
                    text = stringResource(R.string.quick_menu_hint),
                    style = stageText(13, 400),
                    color = StageColors.Muted,
                    maxLines = 2,
                )
                Spacer(Modifier.height(14.mpx))
                if (categories.isEmpty()) {
                    Text(
                        text = stringResource(R.string.quick_menu_empty),
                        style = stageText(16, 400),
                        color = StageColors.Muted,
                    )
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.mpx)) {
                        itemsIndexed(categories, key = { _, c -> c.id }) { index, cat ->
                            val selected = index == selectedCategoryIndex
                            var focused by remember { mutableStateOf(false) }
                            val bg = when {
                                focused -> Color.White.copy(alpha = 0.22f)
                                selected -> Color.White.copy(alpha = 0.10f)
                                else -> Color.Transparent
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.mpx))
                                    .background(bg)
                                    .then(if (index == 0) Modifier.focusRequester(firstCategoryFocus) else Modifier)
                                    .onFocusChanged {
                                        focused = it.isFocused
                                        if (it.isFocused) selectedCategoryIndex = index
                                    }
                                    .clickable {
                                        selectedCategoryIndex = index
                                        if (items.isNotEmpty()) pane = QuickPane.ITEMS
                                    }
                                    .focusable()
                                    .padding(horizontal = 14.mpx, vertical = 12.mpx),
                            ) {
                                Text(
                                    text = cat.name,
                                    style = stageText(17, if (selected || focused) 600 else 400),
                                    color = StageColors.Text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            // Sub column: Items inside selected category
            if (selectedCategory != null) {
                Column(
                    modifier = Modifier
                        .width(420.mpx)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(18.mpx))
                        .background(Color(0xE8161C28))
                        .border(1.mpx, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.mpx))
                        .padding(18.mpx),
                ) {
                    Text(
                        text = selectedCategory.name,
                        style = stageText(20, 700),
                        color = StageColors.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(12.mpx))
                    if (loadingItems || items.isEmpty()) {
                        Text(
                            text = stringResource(if (loadingItems) R.string.quick_menu_loading else R.string.quick_menu_empty),
                            style = stageText(16, 400),
                            color = StageColors.Muted,
                        )
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.mpx)) {
                            itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                                var focused by remember { mutableStateOf(false) }
                                val bg = if (focused) Color.White.copy(alpha = 0.24f) else Color.Transparent
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.mpx))
                                        .background(bg)
                                        .then(if (index == 0) Modifier.focusRequester(firstItemFocus) else Modifier)
                                        .onFocusChanged { focused = it.isFocused }
                                        .clickable {
                                            item.channel?.let(onPickChannel)
                                            item.movie?.let(onPickMovie)
                                            item.series?.let(onPickSeries)
                                            onDismiss()
                                        }
                                        .focusable()
                                        .padding(horizontal = 14.mpx, vertical = 12.mpx),
                                ) {
                                    Text(
                                        text = item.name,
                                        style = stageText(17, if (focused) 600 else 400),
                                        color = StageColors.Text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
