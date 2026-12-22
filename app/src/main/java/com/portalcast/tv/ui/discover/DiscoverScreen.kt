@file:OptIn(ExperimentalComposeUiApi::class, ExperimentalTvMaterial3Api::class, ExperimentalFoundationApi::class)

package com.portalcast.tv.ui.discover

import com.portalcast.tv.ui.Copy
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.lazy.grid.itemsIndexed
import com.portalcast.tv.ui.components.keepColumn
import com.portalcast.tv.ui.components.gridItem
import com.portalcast.tv.ui.components.rememberGridFocus
import com.portalcast.tv.ui.components.revealWithTitle
import com.portalcast.tv.ui.components.FeedAmbient
import androidx.compose.foundation.border
import androidx.compose.ui.window.Dialog
import com.portalcast.tv.ui.components.rememberedIn
import com.portalcast.tv.ui.components.rememberFocusMemory
import com.portalcast.tv.ui.components.focusMemory
import com.portalcast.tv.ui.components.pinOnFocus
import com.portalcast.tv.ui.components.paceHeldUpDown
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableIntStateOf
import com.portalcast.tv.data.model.DiscoverQuery
import com.portalcast.tv.data.model.DiscoverFacets
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Icon
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.bringIntoViewResponder
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.portalcast.tv.appContainer
import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.ui.components.ErrorText
import com.portalcast.tv.ui.components.TvButton
import com.portalcast.tv.ui.components.TvButtonStyle
import com.portalcast.tv.ui.theme.AppColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged

/** How close to a row's / the grid's end (in items) the next page is requested. */
private const val PAGE_AHEAD = 8

/** Share of the screen height the hero (top bar + title/meta/overview) takes; rows scroll below it. */
// The hero's share of the screen. The rows get the rest, and their posters are sized to fit it
// (homePosterWidth): at a fixed 130 dp the titles under them fell off the bottom (owner,
// 2026-10-22).
private const val HERO_FRACTION = 0.42f

/**
 * The poster width for Home's rows: the widest whose row (heading, 8 dp above and below the
 * cards for the focus scale, the 2:3 poster, the title under it after 8 dp and 4 % of the
 * poster, a little air) fits the height the rows have on this screen at this text size.
 */
@Composable
private fun homePosterWidth(rowsHeight: Dp): Dp {
    val line = com.portalcast.tv.ui.components.lineHeightDp(MaterialTheme.typography.bodyMedium)
    val chrome = RowTitleHeight + 16.dp + 8.dp + line + 8.dp
    return com.portalcast.tv.ui.components.posterWidthToFit(rowsHeight, chrome, perWidth = 1.5f * 1.04f)
}

/** Row title height; fixed so every row has the same geometry under the hero. */
private val RowTitleHeight = 34.dp

/**
 * The Discover tab's content pane, hosted by HomeScreen under its top tabs.
 *
 * Layout: a fixed hero in the top [HERO_FRACTION] of the screen (the focused item's
 * backdrop, title, meta line and overview), the rows in a LazyColumn below it. The
 * focused row always scrolls to sit directly under the hero ([RowPinner]).
 * Focus changes only write [HeroFocus]; nothing but the hero reads it.
 *
 * Items handed to the callbacks are regular list items ready for the detail screens:
 * Discover items must already be resolved through `DiscoverRepository.openItem`
 * (raw id, `categoryId` stamped). Continue Watching entries also open the detail
 * screen, which owns Resume.
 */
@Composable
fun DiscoverScreen(
    onOpenMovie: (MediaItem) -> Unit,
    onOpenSeries: (MediaItem) -> Unit,
    modifier: Modifier = Modifier,
    /** Kept for Home's call site; Discover has no Search button (the tabs have Search). */
    @Suppress("UNUSED_PARAMETER") onOpenSearch: () -> Unit = {},
    /** True when coming back from a detail/player: put focus back on the last card. */
    restoreFocus: Boolean = false,
    /** "movie" / "series": the Movies or Series tab (one type, no type switch). Null: Home. */
    fixedType: String? = null,
    /** Opens the per-category browse of a type ("movie" / "series"), from the Filters panel. */
    onOpenCategories: ((String) -> Unit)? = null,
    /** Home's Movies · Series · People chips (HomeScreen), first in the one row under the tabs. */
    sectionChips: (@Composable () -> Unit)? = null,
    /** The NAS library's titles of a type ("movie" / "series"), from the Filters panel. */
    onOpenMyLibrary: ((String) -> Unit)? = null,
    /** A face in the People row. With [onOpenPeople], the row shows after the second row. */
    onOpenPerson: ((Int) -> Unit)? = null,
    /** The People row's last card: everyone of this page's kind. */
    onOpenPeople: (() -> Unit)? = null,
) {
    val container = LocalContext.current.appContainer
    val vm: DiscoverViewModel = viewModel(
        key = "discover:${fixedType ?: "all"}",
        factory = viewModelFactory { initializer { DiscoverViewModel(container.discoverRepository, container.userRepository, fixedType, container.homeSnapshots) } },
    )
    val state by vm.state.collectAsStateWithLifecycle()
    val serverUrl by container.sessionStore.serverUrl.collectAsStateWithLifecycle()
    // Letterboxd-style selectors (DiscoverFilters.kt): which one is open, and where focus
    // goes back to when it closes.
    var openFilter by remember { mutableStateOf<FilterDim?>(null) }
    // The Filters panel; focus goes back to the Filters button when it closes.
    var filtersOpen by remember { mutableStateOf(false) }
    // The menu came back from a selector's values: it shows in place (SidePanel slideIn).
    var filtersMenuBack by remember { mutableStateOf(false) }
    val filtersButton = remember { FocusRequester() }
    var refocusFilters by remember { mutableStateOf(false) }
    LaunchedEffect(refocusFilters) {
        if (!refocusFilters) return@LaunchedEffect
        repeat(20) { if (runCatching { filtersButton.requestFocus() }.isSuccess) { refocusFilters = false; return@LaunchedEffect }; delay(40) }
        refocusFilters = false
    }
    var returnFocusTo by remember { mutableStateOf<FilterDim?>(null) }
    val selectorFocus = remember { FilterDim.entries.associateWith { FocusRequester() } }
    // Measured height of the top bar: the open selector list is drawn right under it.
    var topBarHeightPx by remember { mutableIntStateOf(0) }
    val selectorX = remember { mutableStateMapOf<FilterDim, Float>() }
    var screenX by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(returnFocusTo) {
        val dim = returnFocusTo ?: return@LaunchedEffect
        repeat(20) { if (runCatching { selectorFocus.getValue(dim).requestFocus() }.isSuccess) { returnFocusTo = null; return@LaunchedEffect }; delay(40) }
        returnFocusTo = null
    }
    val hero = remember { HeroFocus() }

    LaunchedEffect(Unit) { vm.onScreenShown() }

    LaunchedEffect(state.navigation) {
        val nav = state.navigation ?: return@LaunchedEffect
        vm.onNavigationHandled()
        if (nav.isSeries) onOpenSeries(nav.item) else onOpenMovie(nav.item)
    }
    LaunchedEffect(state.openError) {
        if (state.openError != null) {
            delay(4_000)
            vm.clearOpenError()
        }
    }
    BackHandler(enabled = state.grid != null) { vm.clearFilter() }
    // A row opened with "See all" (its key); Back returns to the rows.
    var expandedRow by rememberSaveable { mutableStateOf<String?>(null) }
    val expanded = expandedRow?.let { k -> state.visibleRows.firstOrNull { it.key == k } }
    // Back from the grid: the rows come back where they were (rowsState) and focus goes onto
    // the row's "See all" card (the last card focused, vm.lastFocusedKey).
    var backFromGrid by remember { mutableStateOf(false) }
    val rowsState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    BackHandler(enabled = state.grid == null && expanded != null) { expandedRow = null; backFromGrid = true }

    // Until a card is focused the hero shows what the viewer was last watching, with how far in
    // they are (design-system.md, Home), else the first item of the first row.
    val lastWatched = state.continueWatching.firstOrNull()
    val firstItem = remember(state.rows, state.continueWatching) {
        lastWatched?.target ?: state.visibleRows.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()
    }
    LaunchedEffect(firstItem) {
        hero.fallback = firstItem
        hero.fallbackProgress = lastWatched?.let { HeroProgress(it.detail, it.progressPercent) }
    }
    // A type switch reloads every row: drop the stale focused item.
    LaunchedEffect(state.type) { hero.item = null }

    Box(modifier.fillMaxSize().background(AppColors.Background).onGloballyPositioned { screenX = it.positionInWindow().x }) {
        HeroBackdrop(
            focus = hero,
            serverUrl = serverUrl,
            modifier = Modifier.align(Alignment.TopEnd).fillMaxWidth(0.72f).fillMaxHeight(0.68f),
        )

        Column(Modifier.fillMaxSize()) {
            val grid = state.grid
            if (grid != null) {
                TopBar(
                    sectionChips = sectionChips,
                    activeFilters = grid.query.activeCount(),
                    filtersFocus = filtersButton,
                    onOpenFilters = { filtersOpen = true },
                    modifier = Modifier.onSizeChanged { topBarHeightPx = it.height },
                )
                FilterGridContent(grid, serverUrl, hero, onOpen = vm::open, onNearEnd = vm::onGridNearEnd)
            } else if (expanded != null) {
                TopBar(
                    sectionChips = sectionChips,
                    activeFilters = state.grid?.query.activeCount(),
                    filtersFocus = filtersButton,
                    onOpenFilters = { filtersOpen = true },
                    modifier = Modifier.onSizeChanged { topBarHeightPx = it.height },
                )
                RowGridContent(expanded, serverUrl, hero, onOpen = vm::open, onNearEnd = { vm.onRowNearEnd(expanded.key) }, focusFirst = !restoreFocus)
            } else {
                Column(Modifier.fillMaxWidth().fillMaxHeight(HERO_FRACTION)) {
                    TopBar(
                        sectionChips = sectionChips,
                        activeFilters = state.grid?.query.activeCount(),
                        filtersFocus = filtersButton,
                        onOpenFilters = { filtersOpen = true },
                        modifier = Modifier.onSizeChanged { topBarHeightPx = it.height },
                    )
                    HeroInfo(hero, Modifier.fillMaxWidth().weight(1f), serverUrl)
                }
                rowsState.SaveableStateProvider("rows") {
                    RowsContent(
                        state, serverUrl, vm, hero, restoreFocus || backFromGrid, Modifier.fillMaxWidth().weight(1f),
                        people = if (onOpenPerson != null && onOpenPeople != null) PeopleRowSpec(fixedType, onOpenPerson, onOpenPeople) else null,
                        onSeeAll = { row -> backFromGrid = false; expandedRow = row.key },
                    )
                }
            }
        }

        if (state.resolving) {
            Text(
                "Opening…",
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(24.dp)
                    .background(AppColors.Surface, RoundedCornerShape(8.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                color = AppColors.Text,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        if (filtersOpen && openFilter == null) {
            FilterMenu(
                // Coming back from a selector's values: in place, no second slide.
                slideIn = !filtersMenuBack,
                facets = state.facets,
                query = state.grid?.query,
                focus = selectorFocus,
                topPx = topBarHeightPx,
                onOpen = { openFilter = it },
                onClear = vm::clearFilter,
                sources = filterSources(fixedType, onOpenMyLibrary, onOpenCategories) { filtersOpen = false; filtersMenuBack = false },
                onDismiss = { filtersOpen = false; filtersMenuBack = false; refocusFilters = true },
            )
        }
        openFilter?.let { dim ->
            FilterDropdown(
                // Opened from the Filters menu: in its place, no second slide.
                slideIn = !filtersOpen,
                dim = dim,
                facets = state.facets,
                query = state.grid?.query,
                topPx = topBarHeightPx,
                leftPx = ((selectorX[dim] ?: screenX) - screenX).toInt().coerceAtLeast(0),
                // Genres: each press cycles required / left out / off and the list stays open
                // (Back closes it), so several can be set, as on the web.
                onCycle = if (dim == FilterDim.Genre) { value ->
                    vm.applyFilter((state.grid?.query ?: DiscoverQuery(type = state.type)).cycleGenre(value))
                } else null,
                onPick = { value ->
                    val base = state.grid?.query ?: DiscoverQuery(type = state.type)
                    vm.applyFilter(base.with(dim, value))
                    // Picks apply at once and the Filters column stays open (owner, 2026-10-24);
                    // Back closes it, the filters staying set. A one-value list goes back to the
                    // column, as on the phone; Genre stays on its list ("Any" included).
                    if (dim != FilterDim.Genre) { openFilter = null; returnFocusTo = dim; filtersMenuBack = filtersOpen }
                },
                onDismiss = { openFilter = null; returnFocusTo = dim; filtersMenuBack = filtersOpen },
            )
        }
        state.openError?.let { msg ->
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(32.dp)
                    .background(AppColors.Surface, RoundedCornerShape(8.dp))
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) { ErrorText(msg) }
        }
    }

    state.variants?.let { variants ->
        VariantPickerDialog(variants, serverUrl, onChoose = vm::chooseVariant, onDismiss = vm::dismissVariants)
    }
}

/**
 * The one row under the tabs (owner, 2026-10-22; the same as the phone): Home's Movies ·
 * Series · People chips on the left, the Filters button on the right ("Filters · 2" when set).
 */
@Composable
private fun TopBar(
    sectionChips: (@Composable () -> Unit)?,
    activeFilters: Int,
    filtersFocus: FocusRequester,
    onOpenFilters: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(start = 48.dp, end = 48.dp, top = 14.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        sectionChips?.invoke()
        Spacer(Modifier.weight(1f))
        // Solid, not Subtle: it sits over the hero backdrop, where a transparent button with grey
        // text disappeared on bright images (owner, 2026-10-22).
        TvButton(
            text = if (activeFilters > 0) "Filters · $activeFilters" else "Filters",
            onClick = onOpenFilters,
            style = if (activeFilters > 0) TvButtonStyle.Primary else TvButtonStyle.Secondary,
            modifier = Modifier.focusRequester(filtersFocus),
        )
    }
}

@Composable
private fun RowsContent(
    state: DiscoverUiState,
    serverUrl: String?,
    vm: DiscoverViewModel,
    hero: HeroFocus,
    restoreFocus: Boolean,
    modifier: Modifier,
    people: PeopleRowSpec? = null,
    onSeeAll: ((DiscoverRow) -> Unit)? = null,
) {
    val rows = state.visibleRows
    val cw = state.continueWatching
    val ambientItems = remember(rows) { rows.flatMap { it.items.take(12) } }
    FeedAmbient(serverUrl, ambientItems)
    if (rows.isEmpty() && cw.isEmpty()) {
        Box(modifier.fillMaxSize().padding(48.dp), contentAlignment = Alignment.Center) {
            when {
                state.loading -> Text("Loading…", color = AppColors.TextMuted, style = MaterialTheme.typography.bodyLarge)
                state.error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    ErrorText(state.error)
                    TvButton("Retry", onClick = vm::retry, style = TvButtonStyle.Primary)
                }
                else -> Text(state.emptyHint ?: DiscoverViewModel.EMPTY_HINT, color = AppColors.TextMuted, style = MaterialTheme.typography.bodyLarge)
            }
        }
        return
    }
    // Stepping Down brings a whole new row on screen; with the default nested prefetch (2
    // cards) its other ~6 cards were composed inside one frame (up to 48 ms on the TV).
    // Prefetching a full row's worth spreads that over idle frame time instead.
    val listState = rememberLazyListState(prefetchStrategy = remember { LazyListPrefetchStrategy(nestedPrefetchItemCount = 8) })
    // The focused row sits at the top, scrolled there by the list itself (RowPinner): cards
    // focusing do not scroll the page (NoBringIntoView), only their own row, sideways.
    val pinner = com.portalcast.tv.ui.components.rememberRowPinner(listState)
    val rowSpec = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
    val firstRow = (if (cw.isNotEmpty()) 1 else 0) + (if (state.error != null || state.emptyHint != null) 1 else 0)
    val cardPad = with(LocalDensity.current) { remember { PadRectHorizontally(40.dp.toPx()) } }
    // Stable per-screen lambdas: cards get the same instances every recomposition.
    val onFocusItem: (MediaItem) -> Unit = remember(hero) { { item -> hero.item = item; hero.progress = null } }
    val onFocusContinue: (ContinueEntry) -> Unit = remember(hero) {
        { e -> hero.item = e.target; hero.progress = HeroProgress(e.detail, e.progressPercent) }
    }
    val onOpen: (MediaItem) -> Unit = remember(vm) { vm::open }
    val onRowNearEnd: (String) -> Unit = remember(vm) { vm::onRowNearEnd }
    // Back from a title opened here: focus the card it was opened from (Home otherwise fell back
    // to the tabs, which looked like Back jumping away from where the viewer was).
    val restoreRequester = remember { FocusRequester() }
    val restoreKey = remember { if (restoreFocus) vm.lastFocusedKey else null }
    LaunchedEffect(restoreKey) {
        if (restoreKey == null) return@LaunchedEffect
        repeat(20) {
            withFrameNanos { }
            if (runCatching { restoreRequester.requestFocus() }.isSuccess) return@LaunchedEffect
            delay(50)
        }
    }
    val cardModifier: (String) -> Modifier = { key ->
        val base = Modifier.onFocusChanged { if (it.isFocused) vm.lastFocusedKey = key }
        if (key == restoreKey) base.focusRequester(restoreRequester) else base
    }
    BoxWithConstraints(modifier.paceHeldUpDown()) {
    CompositionLocalProvider(
        LocalPosterWidth provides homePosterWidth(maxHeight),
        androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides com.portalcast.tv.ui.components.NoBringIntoView,
    ) {
    LazyColumn(
        Modifier.fillMaxSize(),
        state = listState,
        // Bottom room so the last rows can still scroll up under the hero.
        contentPadding = PaddingValues(bottom = 160.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (cw.isNotEmpty()) {
            item(key = "cw") {
                ContinueWatchingRow(
                    cw,
                    serverUrl,
                    onOpen = vm::openContinueWatching,
                    onRemove = vm::removeContinue,
                    onFocusEntry = onFocusContinue,
                    cardPad = cardPad,
                    cardModifier = cardModifier,
                    rowSpec = rowSpec,
                    modifier = Modifier.pinOnFocus(pinner, 0),
                )
            }
        }
        if (state.error != null) {
            item(key = "error") { ErrorText(state.error, Modifier.padding(horizontal = 48.dp)) }
        } else if (state.emptyHint != null) {
            item(key = "hint") {
                Text(state.emptyHint, color = AppColors.TextMuted, modifier = Modifier.padding(horizontal = 48.dp))
            }
        }
        // People sits after the second row (after the last when there are fewer), as its own
        // item so the pinner can bring it up; the rows below it are one further down the list.
        val peopleAt = if (people != null) minOf(2, rows.size) else rows.size
        val rowItem: @Composable (Int, DiscoverRow, Int) -> Unit = { i, row, listIndex ->
            LaunchedEffect(row.key) { vm.onRowVisible(row.key) }
            // The next row's first posters, so they are drawn at once when it scrolls in.
            rows.getOrNull(i + 1)?.let { next -> PrefetchPosters(next.items, serverUrl) }
            MediaRow(
                row = row,
                serverUrl = serverUrl,
                onOpen = onOpen,
                onFocusItem = onFocusItem,
                onRowNearEnd = onRowNearEnd,
                cardPad = cardPad,
                cardModifier = cardModifier,
                rowSpec = rowSpec,
                modifier = Modifier.pinOnFocus(pinner, listIndex),
                onSeeAll = onSeeAll,
            )
        }
        itemsIndexed(rows.subList(0, peopleAt), key = { _, it -> it.key }) { i, row -> rowItem(i, row, firstRow + i) }
        if (people != null) {
            item(key = "people") { PeopleRowItem(people, Modifier.pinOnFocus(pinner, firstRow + peopleAt)) }
        }
        itemsIndexed(rows.subList(peopleAt, rows.size), key = { _, it -> it.key }) { j, row ->
            rowItem(peopleAt + j, row, firstRow + peopleAt + 1 + j)
        }
    }
    }
    }
}

/** What the People row needs: the page's kind ("movie", "series"; null on Home) and where it leads. */
internal class PeopleRowSpec(val kind: String?, val onOpenPerson: (Int) -> Unit, val onSeeAll: () -> Unit)

@Composable
private fun PeopleRowItem(spec: PeopleRowSpec, modifier: Modifier) {
    com.portalcast.tv.ui.people.PeopleRow(kind = spec.kind, onOpenPerson = spec.onOpenPerson, onSeeAll = spec.onSeeAll, modifier = modifier)
}

@Composable
private fun RowTitle(text: String) {
    Box(Modifier.height(RowTitleHeight).padding(start = 48.dp), contentAlignment = Alignment.BottomStart) {
        Text(text, style = MaterialTheme.typography.titleMedium, color = AppColors.Text, maxLines = 1)
    }
}

@Composable
private fun ContinueWatchingRow(
    entries: List<ContinueEntry>,
    serverUrl: String?,
    onOpen: (ContinueEntry) -> Unit,
    onRemove: (ContinueEntry) -> Unit,
    onFocusEntry: (ContinueEntry) -> Unit,
    cardPad: PadRectHorizontally,
    cardModifier: (String) -> Modifier,
    rowSpec: androidx.compose.foundation.gestures.BringIntoViewSpec,
    modifier: Modifier,
) {
    val memory = rememberFocusMemory()
    // Hold Center on a card: the title menu (with Remove); without one, confirm then remove.
    val titleMenu = com.portalcast.tv.ui.components.LocalTitleMenu.current
    var confirm by remember { mutableStateOf<ContinueEntry?>(null) }
    confirm?.let { entry ->
        RemoveContinueDialog(entry, onRemove = { confirm = null; onRemove(entry) }, onDismiss = { confirm = null })
    }
    Column(modifier) {
        RowTitle("Continue Watching")
        // The row scrolls sideways as before (the page around it does not: NoBringIntoView).
        CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowSpec) {
        LazyRow(
            modifier = Modifier.focusMemory(memory),
            contentPadding = PaddingValues(horizontal = 48.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(entries, key = { it.key }) { e ->
                ContinueCard(
                    title = e.title,
                    detail = e.detail,
                    wideImagePath = e.wideImagePath,
                    posterPath = e.imagePath,
                    serverUrl = serverUrl,
                    progressPercent = e.progressPercent,
                    onClick = { onOpen(e) },
                    onLongClick = titleMenu?.let { open -> { open(com.portalcast.tv.ui.components.TitleMenuTarget(e.target, onRemoveFromContinue = { onRemove(e) })) } } ?: { confirm = e },
                    onFocused = { onFocusEntry(e) },
                    modifier = cardModifier("cw|${e.key}").rememberedIn(memory).bringIntoViewResponder(cardPad),
                )
            }
        }
        }
    }
}

@Composable
private fun RemoveContinueDialog(entry: ContinueEntry, onRemove: () -> Unit, onDismiss: () -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(entry.key) { repeat(10) { withFrameNanos { }; if (runCatching { first.requestFocus() }.isSuccess) return@LaunchedEffect } }
    // The dialog opens while Center is still held (it is a long press): until that key is
    // released, every key is swallowed, or the release itself pressed the focused button.
    var armed by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .onPreviewKeyEvent { ev ->
                    if (armed) return@onPreviewKeyEvent false
                    if (ev.type == KeyEventType.KeyUp) armed = true
                    true
                }
                .width(520.dp)
                .background(AppColors.Background.copy(alpha = 0.97f), RoundedCornerShape(16.dp))
                .border(1.dp, AppColors.GlassBorder, RoundedCornerShape(16.dp))
                .padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(entry.title, style = MaterialTheme.typography.titleLarge, color = AppColors.Text, maxLines = 2)
            Text("Remove it from Continue Watching? Your place in it is forgotten.", style = MaterialTheme.typography.bodyMedium, color = AppColors.TextMuted)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // Cancel is focused first: removing takes a deliberate Left + Center.
                TvButton("Remove", onClick = onRemove, style = TvButtonStyle.Primary)
                TvButton("Cancel", onClick = onDismiss, modifier = Modifier.focusRequester(first))
            }
        }
    }
}

@Composable
private fun MediaRow(
    row: DiscoverRow,
    serverUrl: String?,
    onOpen: (MediaItem) -> Unit,
    onFocusItem: (MediaItem) -> Unit,
    onRowNearEnd: (String) -> Unit,
    cardPad: PadRectHorizontally,
    cardModifier: (String) -> Modifier,
    rowSpec: androidx.compose.foundation.gestures.BringIntoViewSpec,
    modifier: Modifier,
    /** The last card: every title of the row as a grid. */
    onSeeAll: ((DiscoverRow) -> Unit)? = null,
) {
    val listState = rememberLazyListState()
    val titleMenu = com.portalcast.tv.ui.components.LocalTitleMenu.current
    val hidden by com.portalcast.tv.ui.components.HiddenTitles.ids.collectAsStateWithLifecycle()
    val nearEnd by rememberUpdatedState(onRowNearEnd)
    LaunchedEffect(listState, row.key) {
        snapshotFlow {
            val info = listState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: -1) to info.totalItemsCount
        }.distinctUntilChanged().collect { (last, total) ->
            if (total > 0 && last >= total - PAGE_AHEAD) nearEnd(row.key)
        }
    }
    val memory = rememberFocusMemory()
    Column(modifier) {
        RowTitle(row.title)
        if (!row.loaded) {
            PlaceholderRow()
            return@Column
        }
        CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowSpec) {
        LazyRow(
            state = listState,
            modifier = Modifier.focusMemory(memory),
            contentPadding = PaddingValues(horizontal = 48.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(row.items.filterNot { com.portalcast.tv.ui.components.titleContentId(it) in hidden }, key = { it.id }) { item ->
                PosterCard(
                    title = item.displayTitle,
                    subtitle = null,
                    imagePath = item.screenshotUri,
                    serverUrl = serverUrl,
                    onClick = { onOpen(item) },
                    onFocused = { onFocusItem(item) },
                    onLongClick = titleMenu?.let { open -> { open(com.portalcast.tv.ui.components.TitleMenuTarget(item)) } },
                    channel = item.network,
                    channelLogo = item.networkLogo,
                    badge = item.localBadge,
                    rating = ratingOrNull(item.ratingBest),
                    modifier = cardModifier("${row.key}|${item.id}").rememberedIn(memory).bringIntoViewResponder(cardPad),
                )
            }
            if (onSeeAll != null && row.items.size >= SEE_ALL_MIN) {
                item(key = "see-all") {
                    SeeAllCard(onClick = { onSeeAll(row) }, modifier = cardModifier("${row.key}|see-all").rememberedIn(memory).bringIntoViewResponder(cardPad))
                }
            }
        }
        }
    }
}

/** Rows shorter than this show everything already: no "See all". */
private const val SEE_ALL_MIN = 8

/** A poster-sized card ending a row: opens every title of it. */
@Composable
private fun SeeAllCard(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(10.dp)
    androidx.tv.material3.Surface(
        onClick = onClick,
        modifier = modifier.width(LocalPosterWidth.current).posterAspect(),
        shape = androidx.tv.material3.ClickableSurfaceDefaults.shape(shape = shape),
        scale = androidx.tv.material3.ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
        border = androidx.tv.material3.ClickableSurfaceDefaults.border(
            border = androidx.tv.material3.Border(androidx.compose.foundation.BorderStroke(1.dp, AppColors.GlassBorder), shape = shape),
            focusedBorder = androidx.tv.material3.Border(androidx.compose.foundation.BorderStroke(2.dp, AppColors.Focus), shape = shape),
        ),
        colors = androidx.tv.material3.ClickableSurfaceDefaults.colors(containerColor = AppColors.GlassFill, focusedContainerColor = AppColors.GlassFillFocused),
    ) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            androidx.tv.material3.Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = AppColors.Text,
                modifier = Modifier.size(40.dp),
            )
            Text("See all", style = MaterialTheme.typography.titleSmall, color = AppColors.Text)
        }
    }
}

@Composable
private fun PlaceholderRow() {
    Row(
        Modifier.padding(horizontal = 48.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        repeat(7) {
            Box(
                Modifier
                    .width(LocalPosterWidth.current)
                    .posterAspect()
                    .background(AppColors.Surface, RoundedCornerShape(10.dp)),
            )
        }
    }
}

@Composable
private fun FilterGridContent(
    grid: FilterGrid,
    serverUrl: String?,
    hero: HeroFocus,
    onOpen: (MediaItem) -> Unit,
    onNearEnd: () -> Unit,
) {
    val label = listOfNotNull(
        (grid.query.genres + grid.query.notGenres.map { "not $it" }).takeIf { it.isNotEmpty() }?.joinToString(" + "),
        grid.query.country,
        grid.query.language,
    ).joinToString(" · ")
    Column(Modifier.fillMaxSize()) {
        Text(
            if (grid.loading) label else "$label  (${grid.total})",
            style = MaterialTheme.typography.titleMedium,
            color = AppColors.TextMuted,
            modifier = Modifier.padding(horizontal = 48.dp, vertical = 8.dp),
        )
        when {
            grid.loading -> Text("Loading…", color = AppColors.TextMuted, modifier = Modifier.padding(48.dp))
            grid.error != null -> ErrorText(grid.error, Modifier.padding(48.dp))
            grid.items.isEmpty() -> Text(Copy.Discover.NO_MATCH, color = AppColors.TextMuted, modifier = Modifier.padding(48.dp))
            else -> TitleGrid(grid.items, serverUrl, hero, onOpen, onNearEnd)
        }
    }
}

/** A row opened with its "See all" card: every title of it as a grid, paging as the row does. */
@Composable
private fun RowGridContent(
    row: DiscoverRow,
    serverUrl: String?,
    hero: HeroFocus,
    onOpen: (MediaItem) -> Unit,
    onNearEnd: () -> Unit,
    /** Opened just now (not back from a title): focus its first title (the card that opened it is gone). */
    focusFirst: Boolean,
) {
    Column(Modifier.fillMaxSize()) {
        Text(
            row.title,
            style = MaterialTheme.typography.titleMedium,
            color = AppColors.Text,
            modifier = Modifier.padding(horizontal = 48.dp, vertical = 8.dp),
        )
        if (row.items.isEmpty()) Text("Loading…", color = AppColors.TextMuted, modifier = Modifier.padding(48.dp))
        else TitleGrid(row.items, serverUrl, hero, onOpen, onNearEnd, focusFirst)
    }
}

/** Titles as a grid of posters, a column per poster width; [onNearEnd] when the end comes near. */
@Composable
private fun TitleGrid(
    items: List<MediaItem>,
    serverUrl: String?,
    hero: HeroFocus,
    onOpen: (MediaItem) -> Unit,
    onNearEnd: () -> Unit,
    focusFirst: Boolean = false,
) {
    val hidden by com.portalcast.tv.ui.components.HiddenTitles.ids.collectAsStateWithLifecycle()
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (!focusFirst) return@LaunchedEffect
        repeat(20) { withFrameNanos { }; if (runCatching { first.requestFocus() }.isSuccess) return@LaunchedEffect }
    }
    val gridState = rememberLazyGridState()
    val nearEnd by rememberUpdatedState(onNearEnd)
    LaunchedEffect(gridState) {
        snapshotFlow {
            val info = gridState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: -1) to info.totalItemsCount
        }.distinctUntilChanged().collect { (last, total) ->
            if (total > 0 && last >= total - PAGE_AHEAD) nearEnd()
        }
    }
    val memory = rememberFocusMemory()
    val gridFocus = rememberGridFocus(gridState)
    LazyVerticalGrid(
        // Exactly poster-wide columns: Adaptive made cells wider than the fixed-width
        // card, which then sat at the left of its cell with uneven gaps.
        columns = GridCells.FixedSize(PosterWidth),
        state = gridState,
        modifier = Modifier.fillMaxSize().keepColumn(gridFocus, items.size).focusMemory(memory),
        contentPadding = PaddingValues(horizontal = 48.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        itemsIndexed(items.filterNot { com.portalcast.tv.ui.components.titleContentId(it) in hidden }, key = { _, it -> it.id }) { i, item ->
            PosterCard(
                title = item.displayTitle,
                subtitle = item.displayYear,
                imagePath = item.screenshotUri,
                serverUrl = serverUrl,
                onClick = { onOpen(item) },
                onFocused = { hero.item = item },
                onLongClick = com.portalcast.tv.ui.components.LocalTitleMenu.current?.let { open -> { open(com.portalcast.tv.ui.components.TitleMenuTarget(item)) } },
                channel = item.network,
                channelLogo = item.networkLogo,
                badge = item.localBadge,
                modifier = (if (i == 0) Modifier.focusRequester(first) else Modifier).rememberedIn(memory).gridItem(gridFocus, i).revealWithTitle(),
            )
        }
    }
}

/**
 * The Filters panel's Sources: My library, then IPTV categories, for the type shown; on Home
 * (both types) one of each per type, named " · Movies" / " · Series" (owner 2026-11-13: "if both
 * then we show all filters for both"; the web's Filters sheet lists the same).
 */
internal fun filterSources(
    fixedType: String?,
    onOpenMyLibrary: ((String) -> Unit)?,
    onOpenCategories: ((String) -> Unit)?,
    close: () -> Unit,
): List<FilterSource> {
    val types = fixedType?.let { listOf(it) } ?: listOf("movie", "series")
    fun named(label: String, type: String) = if (fixedType != null) label else "$label · ${if (type == "series") "Series" else "Movies"}"
    return types.mapNotNull { t -> onOpenMyLibrary?.let { open -> FilterSource(named("My library", t), "Files on your NAS") { close(); open(t) } } } +
        types.mapNotNull { t -> onOpenCategories?.let { open -> FilterSource(named("IPTV categories", t), "Your provider's own categories") { close(); open(t) } } }
}
