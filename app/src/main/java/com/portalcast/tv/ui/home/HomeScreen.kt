package com.portalcast.tv.ui.home

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import kotlinx.coroutines.Job
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.portalcast.tv.appContainer
import com.portalcast.tv.data.model.MediaItem
import com.portalcast.tv.ui.components.PortalcastLogo
import com.portalcast.tv.ui.components.PortalcastSymbol
import com.portalcast.tv.ui.SelectedItemHolder
import com.portalcast.tv.ui.discover.DiscoverScreen
import com.portalcast.tv.ui.search.SearchScreen
import com.portalcast.tv.ui.live.LiveScreen
import com.portalcast.tv.ui.movies.MoviesScreen
import com.portalcast.tv.ui.nav.HomeTab
import com.portalcast.tv.ui.series.SeriesScreen
import com.portalcast.tv.ui.theme.AppColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Height of the tab bar along the top. */
private val TabBarHeight = 72.dp

/** How long focus rests on a tab before the screen follows it (Center switches at once). */
private const val TAB_SWITCH_DELAY_MS = 350L

/**
 * The tabs left to right, the same five everywhere (phone bottom bar, PC and TV top tabs;
 * design-system.md, Navigation); a Settings icon follows them. Movies, Series and People are
 * chips at the top of Home ([SectionTabs]) and count as Home here.
 */
/** A second Back within this long leaves the app. */
private const val EXIT_BACK_WINDOW_MS = 2_000L

private val TopTabs = listOf(HomeTab.DISCOVER, HomeTab.LIVE, HomeTab.SPORTS, HomeTab.SEARCH, HomeTab.MY_LIST)

/**
 * Home's sections: the chips row Movies · Series (Home itself when none is chosen). People is a
 * row in the middle of Home, Movies and Series now (owner 2026-12-03); its last card opens
 * [HomeTab.PEOPLE], which still counts as Home's.
 */
private val SectionTabs = listOf(HomeTab.MOVIES, HomeTab.SERIES)

/**
 * Where a chip leads from [current] (owner 2026-11-13). Movies and Series are two switches over
 * Home, which shows both: from Home one of them narrows to it, the other one then brings both
 * back (Home), and the only one on, chosen again, does too. Cast opens Cast; again, Home.
 */
internal fun nextSection(current: HomeTab, chip: HomeTab): HomeTab = when {
    chip == HomeTab.PEOPLE -> if (current == HomeTab.PEOPLE) HomeTab.DISCOVER else HomeTab.PEOPLE
    current == HomeTab.MOVIES || current == HomeTab.SERIES -> HomeTab.DISCOVER
    else -> chip
}

/** Whether a chip shows as on: Movies and Series both on Home, else the section open. */
internal fun sectionOn(current: HomeTab, chip: HomeTab): Boolean =
    chip == current || (current == HomeTab.DISCOVER && chip != HomeTab.PEOPLE)

/** The top tab a screen belongs to: Movies, Series and People are Home's. */
private fun topTabOf(t: HomeTab): HomeTab = if (t in SectionTabs || t == HomeTab.PEOPLE) HomeTab.DISCOVER else t

/**
 * Home: text tabs along the top (Home, Live TV, Movies, Series, Search, My List, Settings; the
 * design system's Fjord-style layout) over the selected tab's content. Up from the content's
 * top reaches the tabs, Down goes back in. Resting on a tab for [TAB_SWITCH_DELAY_MS] shows its
 * screen (Center at once) and remembers it in `LocalPrefs.lastTab`. Back: first to the tabs,
 * then out of the app.
 *
 * @param initialTab the route's tab; the default (Discover) yields to the remembered tab.
 * @param onOpenMovie / [onOpenSeries] navigate to the detail routes (the item is already in [SelectedItemHolder]).
 * @param onPlay navigate to the player (the session is already in `PlaybackHolder`).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun HomeScreen(
    initialTab: HomeTab,
    onOpenMovie: (MediaItem) -> Unit,
    onOpenSeries: (MediaItem) -> Unit,
    onPlay: () -> Unit,
    onOpenPerson: (Int) -> Unit = {},
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = context.appContainer.localPrefs
    val scope = rememberCoroutineScope()

    val savedTab by produceState<HomeTab?>(initialValue = null) {
        value = runCatching { prefs.lastTab.first() }.getOrNull()?.let { HomeTab.fromRoute(it) } ?: HomeTab.DISCOVER
    }
    var tab by rememberSaveable { mutableStateOf<HomeTab?>(null) }
    LaunchedEffect(savedTab) {
        val saved = savedTab
        if (tab == null && saved != null) tab = if (initialTab != HomeTab.DISCOVER) initialTab else saved
    }

    // Was Home shown before in this back-stack entry? Then we are coming back from a child
    // screen and the content should restore its own focus.
    var visited by rememberSaveable { mutableStateOf(false) }
    /** Settings was opened from here; true still when it closes: focus goes back to the gear, also after another theme. */
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var restorePending by remember { mutableStateOf(visited && !settingsOpen) }
    /** A page opened from the Filters panel (categories, My library) was closed: focus goes to the Filters button. */
    var backToFilters by remember { mutableStateOf(false) }
    var tabsFocused by remember { mutableStateOf(false) }
    /** The Movies or Series tab showing its per-category browse instead of its rows. */
    var categories by rememberSaveable { mutableStateOf<HomeTab?>(null) }
    /** With [categories] / [homeCategories]: My library (the NAS files) instead of the IPTV categories. */
    var library by rememberSaveable { mutableStateOf(false) }
    /** Home showing a type's per-category browse (Filters › Sources there lists both types). */
    var homeCategories by rememberSaveable { mutableStateOf<HomeTab?>(null) }
    /** People opened from a People row: whose ("movie", "series"; null everyone) and the page Back returns to. */
    var peopleKind by rememberSaveable { mutableStateOf<String?>(null) }
    var peopleFrom by rememberSaveable { mutableStateOf(HomeTab.DISCOVER) }
    /** Sports' "Find channel": a Live TV search handed to the Search tab once. */
    var searchFor by remember { mutableStateOf<String?>(null) }
    var contentFocused by remember { mutableStateOf(false) }
    val tabRequesters = remember { HomeTab.entries.associateWith { FocusRequester() } }
    val settingsRequester = remember { FocusRequester() }
    val tabRowEntry = remember { TabRowEntry(settingsRequester) }
    // The chip just chosen (Movies / Series / Cast): focus returns to it on the next screen.
    val chipRequesters = remember { SectionTabs.associateWith { FocusRequester() } }
    var chipFocus by remember { mutableStateOf<HomeTab?>(null) }
    // Where focus waits, invisible, while a chip switches the section: the chip pressed leaves the
    // screen with its section, and focus fell onto the Home tab for a frame or two (a visible
    // flicker, owner 2026-10-24) before going to the new screen's chip.
    val parking = remember { FocusRequester() }
    LaunchedEffect(chipFocus, tab) {
        val t = chipFocus ?: return@LaunchedEffect
        // Up to ~6 s: the next screen draws its chips once it has loaded, which after a server
        // restart took over a second, and focus then fell to the Home tab (owner, 2026-10-23).
        repeat(120) {
            withFrameNanos { }
            if (runCatching { chipRequesters.getValue(t).requestFocus() }.isSuccess) { chipFocus = null; return@LaunchedEffect }
            delay(40)
        }
        chipFocus = null
    }

    val current = tab
    fun focusTabs() {
        val target = current?.let { tabRequesters[topTabOf(it)] } ?: return
        runCatching { target.requestFocus() }
    }

    val contentRequester = remember { FocusRequester() }
    LaunchedEffect(current != null) {
        if (current == null) return@LaunchedEffect
        if (settingsOpen) {
            tabRowEntry.focusSettings { tabsFocused }
            settingsOpen = false
        } else if (restorePending) {
            delay(400)
            restorePending = false
            // Back from a child screen: the tab should have restored its own focus. If it didn't,
            // go into the content, not the tabs (landing on the tabs on Back looked like a bug).
            if (!contentFocused && !tabsFocused) {
                runCatching { contentRequester.requestFocus() }
                withFrameNanos { }
                if (!contentFocused && !tabsFocused) focusTabs()
            }
        } else {
            withFrameNanos { }
            focusTabs()
        }
        visited = true
    }

    // Focus recovery: when the focused element disappears (e.g. a Retry button replaced by the
    // content it loaded) nothing on screen has focus and the remote does nothing visible.
    // Move focus into the content (first focusable child), falling back to the tabs.
    LaunchedEffect(contentFocused, tabsFocused, restorePending, chipFocus, settingsOpen, backToFilters) {
        if (current == null || contentFocused || tabsFocused || restorePending || chipFocus != null || settingsOpen || backToFilters) return@LaunchedEffect
        delay(250)
        runCatching { contentRequester.requestFocus() }
        withFrameNanos { }
        if (!contentFocused && !tabsFocused) focusTabs()
    }

    if (current == null) return

    val openMovie: (MediaItem) -> Unit = { item -> SelectedItemHolder.put(item); onOpenMovie(item) }
    val openSeries: (MediaItem) -> Unit = { item -> SelectedItemHolder.put(item); onOpenSeries(item) }

    fun select(t: HomeTab) {
        if (t == tab) return
        tab = t
        restorePending = false
        scope.launch { runCatching { prefs.setLastTab(t.route) } }
    }

    // A tab switch follows focus once it rests; a newer focus cancels the pending one. Held
    // outside Compose state: a d-pad step across the tabs recomposes nothing.
    val pendingSwitch = remember { arrayOfNulls<Job>(1) }
    // Which end of the tab row has focus: -1 the first tab, 1 Settings, 0 between (no recomposition).
    val tabEdge = remember { IntArray(1) }
    val lastBackAt = remember { LongArray(1) }
    fun focusOnTab(t: HomeTab) {
        pendingSwitch[0]?.cancel()
        // Resting on the tab the screen belongs to does nothing: focus lands on Home while
        // Movies / Series / Cast are open (they are Home's), and that used to switch to Home.
        if (t == tab || t == tab?.let(::topTabOf)) return
        pendingSwitch[0] = scope.launch { delay(TAB_SWITCH_DELAY_MS); select(t) }
    }

    // Back: from the content to the tabs, from another tab to Home (Movies, Series and Cast
    // are Home's), from Home out of the app, as TV apps do (owner, 2026-10-23: Back on Live TV
    // closed the app instead of going Home).
    BackHandler {
        when {
            current != HomeTab.DISCOVER && !tabsFocused -> focusTabs()
            current != HomeTab.DISCOVER -> {
                pendingSwitch[0]?.cancel()
                select(HomeTab.DISCOVER)
                runCatching { tabRequesters.getValue(HomeTab.DISCOVER).requestFocus() }
            }
            // Out of the app with a second Back within 2 s (owner, 2026-10-24), also from Home's
            // rows: the first Back there goes up to the tabs and says so (owner 2026-10-29: two
            // Backs did not exit, the first one only reached the tabs).
            android.os.SystemClock.uptimeMillis() - lastBackAt[0] < EXIT_BACK_WINDOW_MS -> (context as? Activity)?.finish()
            else -> {
                if (!tabsFocused) focusTabs()
                lastBackAt[0] = android.os.SystemClock.uptimeMillis()
                android.widget.Toast.makeText(context, "Press Back again to exit", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    com.portalcast.tv.ui.components.IptvStatusPoller()
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.size(1.dp).focusRequester(parking).focusable())
        // No rotating backdrop behind the tabs (owner, 2026-10-22: a plain black-blue page).
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(TabBarHeight)
                    .background(Brush.verticalGradient(0f to AppColors.Background, 1f to AppColors.Background.copy(alpha = 0.6f)))
                    .onFocusChanged { tabsFocused = it.hasFocus }
                    .onPreviewKeyEvent { e ->
                        // Focus leaves the tabs only Down. Done here, not with an exit focus
                        // property: with one, Compose 1.7 dropped Down into a list that restores
                        // its last item (focusMemory), so after Live TV -> a channel -> Up, Down
                        // stayed on the tab (owner, 2026-10-24; LiveFocusTest).
                        if (e.type == KeyEventType.KeyDown) when (e.key) {
                            Key.DirectionUp -> return@onPreviewKeyEvent true
                            Key.DirectionLeft -> if (tabEdge[0] < 0) return@onPreviewKeyEvent true
                            Key.DirectionRight -> if (tabEdge[0] > 0) return@onPreviewKeyEvent true
                            else -> Unit
                        }
                        if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionDown) {
                            scope.launch {
                                withFrameNanos { }
                                withFrameNanos { }
                                repeat(30) {
                                    if (contentFocused || !tabsFocused) return@launch
                                    runCatching { contentRequester.requestFocus() }
                                    withFrameNanos { }
                                    if (contentFocused) return@launch
                                    delay(100)
                                }
                            }
                        }
                        false
                    }
                    // Entering the tabs (Up from the content) always lands on the CURRENT tab
                    // (back from Settings: on the gear, TabRowEntry).
                    .focusProperties {
                        enter = { tabRowEntry.target(tabRequesters.getValue(topTabOf(current))) }
                    }
                    .focusGroup()
                    .padding(horizontal = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PortalcastLogo(height = 26.dp)
                Spacer(Modifier.width(28.dp))
                for (t in TopTabs) {
                    TopTab(
                        label = t.title,
                        selected = t == topTabOf(current),
                        // Center switches at once; resting on a tab switches after a moment.
                        onClick = { pendingSwitch[0]?.cancel(); select(t) },
                        onFocused = { tabEdge[0] = if (t == TopTabs.first()) -1 else 0; focusOnTab(t) },
                        modifier = Modifier.focusRequester(tabRequesters.getValue(t)),
                    )
                }
                Spacer(Modifier.weight(1f))
                TopTab(
                    label = "Settings",
                    icon = Icons.Filled.Settings,
                    selected = false,
                    onClick = { settingsOpen = true; onOpenSettings() },
                    onFocused = { tabEdge[0] = 1; pendingSwitch[0]?.cancel() },
                    modifier = Modifier.focusRequester(settingsRequester),
                )
            }
            // Home and its sections: the chips Movies · Series · People open the row of the
            // screen itself (with its Filters), so there is one row under the tabs.
            val sectionChips: @Composable () -> Unit = {
                for (t in SectionTabs) {
                    SectionChip(
                        label = t.title,
                        // Home shows movies and series: both on there (owner 2026-11-03), the
                        // same light fill as a section chosen (owner 2026-11-13: no other colour).
                        on = sectionOn(current, t),
                        onClick = {
                            pendingSwitch[0]?.cancel()
                            val next = nextSection(current, t)
                            // The next screen draws its own chips: focus goes back onto this one.
                            chipFocus = t
                            runCatching { parking.requestFocus() }
                            select(next)
                        },
                        modifier = Modifier.focusRequester(chipRequesters.getValue(t)),
                    )
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .onFocusChanged { contentFocused = it.hasFocus }
                    .focusRequester(contentRequester)
                    // Focus leaves the content only Up, and then always onto the CURRENT tab. Without
                    // this, Up from the top landed on whichever tab was nearest above, and Down on the
                    // last row (or Left/Right at an edge) had nowhere sensible to go. Only the
                    // remote's keys: Compose also asks this when the app moves focus itself
                    // (Back to the tabs, the chip parking), and a Cancel there left focus on the
                    // title, so Back from the rows did nothing (owner, 2026-10-29).
                    .focusProperties {
                        exit = { dir ->
                            when (dir) {
                                FocusDirection.Up -> tabRequesters.getValue(topTabOf(current))
                                FocusDirection.Down, FocusDirection.Left, FocusDirection.Right -> FocusRequester.Cancel
                                else -> FocusRequester.Default
                            }
                        }
                    }
                    .focusGroup(),
            ) {
                when (current) {
                    HomeTab.SEARCH -> SearchScreen(
                        onOpenMovie = openMovie, onOpenSeries = openSeries, onPlay = onPlay, onOpenPerson = onOpenPerson, restoreFocus = restorePending,
                        liveQuery = searchFor, onLiveQueryUsed = { searchFor = null },
                    )
                    HomeTab.SPORTS -> com.portalcast.tv.ui.sports.SportsScreen(
                        onPlay = onPlay,
                        onFindChannel = { q -> searchFor = q; select(HomeTab.SEARCH) },
                        restoreFocus = restorePending,
                    )
                    HomeTab.DISCOVER -> when (homeCategories) {
                        HomeTab.MOVIES -> {
                            BackHandler { homeCategories = null; backToFilters = true }
                            MoviesScreen(onOpenMovie = openMovie, restoreFocus = restorePending, library = library)
                        }
                        HomeTab.SERIES -> {
                            BackHandler { homeCategories = null; backToFilters = true }
                            SeriesScreen(onOpenSeries = openSeries, restoreFocus = restorePending, library = library)
                        }
                        else -> DiscoverScreen(
                            onOpenMovie = openMovie, onOpenSeries = openSeries, onOpenSearch = { select(HomeTab.SEARCH) }, restoreFocus = restorePending,
                            focusFilters = backToFilters, onFiltersFocused = { backToFilters = false },
                            onOpenCategories = { type -> library = false; homeCategories = tabOfType(type) },
                            onOpenMyLibrary = { type -> library = true; homeCategories = tabOfType(type) },
                            sectionChips = sectionChips,
                            onOpenPerson = onOpenPerson,
                            onOpenPeople = { peopleKind = null; peopleFrom = HomeTab.DISCOVER; select(HomeTab.PEOPLE); restorePending = true },
                        )
                    }
                    HomeTab.LIVE -> LiveScreen(onPlay = onPlay, restoreFocus = restorePending)
                    HomeTab.PEOPLE -> {
                        BackHandler { select(peopleFrom); restorePending = true }
                        com.portalcast.tv.ui.people.PeopleScreen(onOpenPerson = onOpenPerson, restoreFocus = restorePending, sectionChips = sectionChips, kind = peopleKind)
                    }
                    HomeTab.MY_LIST -> com.portalcast.tv.ui.mylist.MyListScreen(onOpenMovie = openMovie, onOpenSeries = openSeries, restoreFocus = restorePending, onPlay = onPlay)
                    // Movies / Series: Home's layout for one type; Categories opens the per-category
                    // browse, Back returns (design-system.md, Screens).
                    HomeTab.MOVIES -> if (categories == HomeTab.MOVIES) {
                        BackHandler { categories = null; backToFilters = true }
                        MoviesScreen(onOpenMovie = openMovie, restoreFocus = restorePending, library = library)
                    } else {
                        DiscoverScreen(
                            onOpenMovie = openMovie, onOpenSeries = openSeries, restoreFocus = restorePending, fixedType = "movie",
                            focusFilters = backToFilters, onFiltersFocused = { backToFilters = false },
                            onOpenCategories = { _ -> library = false; categories = HomeTab.MOVIES },
                            onOpenMyLibrary = { _ -> library = true; categories = HomeTab.MOVIES },
                            sectionChips = sectionChips,
                            onOpenPerson = onOpenPerson,
                            onOpenPeople = { peopleKind = "movie"; peopleFrom = HomeTab.MOVIES; select(HomeTab.PEOPLE); restorePending = true },
                        )
                    }
                    HomeTab.SERIES -> if (categories == HomeTab.SERIES) {
                        BackHandler { categories = null; backToFilters = true }
                        SeriesScreen(onOpenSeries = openSeries, restoreFocus = restorePending, library = library)
                    } else {
                        DiscoverScreen(
                            onOpenMovie = openMovie, onOpenSeries = openSeries, restoreFocus = restorePending, fixedType = "series",
                            focusFilters = backToFilters, onFiltersFocused = { backToFilters = false },
                            onOpenCategories = { _ -> library = false; categories = HomeTab.SERIES },
                            onOpenMyLibrary = { _ -> library = true; categories = HomeTab.SERIES },
                            sectionChips = sectionChips,
                            onOpenPerson = onOpenPerson,
                            onOpenPeople = { peopleKind = "series"; peopleFrom = HomeTab.SERIES; select(HomeTab.PEOPLE); restorePending = true },
                        )
                    }
                }
            }
        }

        // Internet down: IPTV cards are dimmed, local titles keep playing.
        com.portalcast.tv.ui.components.IptvOfflineBanner(
            Modifier.align(androidx.compose.ui.Alignment.TopCenter).padding(top = TabBarHeight + 8.dp),
        )
    }
}

/**
 * One tab: its name in `titleMedium`, the current one in `text` with a 2 high `primary` line
 * under it, the others `textMuted`; focus adds a light fill and the white ring.
 */
@Composable
private fun TopTab(
    label: String,
    selected: Boolean,
    icon: ImageVector? = null,
    onClick: () -> Unit,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    Surface(
        onClick = onClick,
        modifier = modifier.onFocusChanged { if (it.isFocused) onFocused() },
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
        border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(2.dp, AppColors.Focus), shape = shape)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = if (selected) AppColors.Text else AppColors.TextMuted,
            focusedContainerColor = Color.White.copy(alpha = 0.12f),
            focusedContentColor = AppColors.Text,
            pressedContainerColor = Color.White.copy(alpha = 0.12f),
            pressedContentColor = AppColors.Text,
        ),
    ) {
        Column(Modifier.width(IntrinsicSize.Max).padding(horizontal = 14.dp, vertical = 8.dp)) {
            if (icon != null) {
                Icon(icon, contentDescription = label, modifier = Modifier.size(24.dp))
            } else {
                Text(
                    label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(4.dp))
            Box(Modifier.fillMaxWidth().height(2.dp).background(if (selected) AppColors.Primary else Color.Transparent))
        }
    }
}

/** The Movies or Series section for a type ("movie" / "series"). */
private fun tabOfType(type: String): HomeTab = if (type == "series") HomeTab.SERIES else HomeTab.MOVIES

/**
 * A chip of Home's sections row: lightly filled when [on] (Movies and Series on Home, or the
 * section open; owner 2026-11-13: that light grey, not a white or blue fill), outlined otherwise;
 * the focus ring. The same on the web (SectionChips.tsx).
 */
@Composable
private fun SectionChip(label: String, on: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(50)
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, Color.White.copy(alpha = if (on) 0.4f else 0.25f)), shape = shape),
            focusedBorder = Border(BorderStroke(2.dp, AppColors.Focus), shape = shape),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (on) Color.White.copy(alpha = 0.15f) else Color.Transparent,
            contentColor = AppColors.Text,
            focusedContainerColor = Color.White.copy(alpha = if (on) 0.24f else 0.12f),
            focusedContentColor = AppColors.Text,
        ),
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 18.dp, vertical = 7.dp))
    }
}
