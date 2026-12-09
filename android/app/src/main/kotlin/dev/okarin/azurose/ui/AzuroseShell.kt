package dev.okarin.azurose.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import dev.okarin.azurose.CollectionsViewModel
import dev.okarin.azurose.LibraryViewModel
import dev.okarin.azurose.StatsViewModel
import dev.okarin.azurose.media.PlaybackHub
import dev.okarin.azurose.ui.components.LocalIsPlaying
import dev.okarin.azurose.ui.components.LocalLikedIds
import dev.okarin.azurose.ui.components.LocalNowPlayingId
import dev.okarin.azurose.ui.components.MiniBar
import dev.okarin.azurose.ui.icons.AppIcons
import dev.okarin.azurose.ui.motion.ScreenMove
import dev.okarin.azurose.ui.motion.playerEnterTransition
import dev.okarin.azurose.ui.motion.playerExitTransition
import dev.okarin.azurose.ui.motion.screenTransform
import dev.okarin.azurose.ui.nav.NavState
import dev.okarin.azurose.ui.nav.Route
import dev.okarin.azurose.ui.nav.Tab
import dev.okarin.azurose.ui.nav.encodeRoute
import dev.okarin.azurose.ui.nav.poppedRouteKeys
import dev.okarin.azurose.ui.nav.routeKeys
import dev.okarin.azurose.ui.screens.AlbumDetailScreen
import dev.okarin.azurose.ui.screens.ArtistDetailScreen
import dev.okarin.azurose.ui.screens.LibraryScreen
import dev.okarin.azurose.ui.screens.NowPlayingScreen
import dev.okarin.azurose.ui.screens.PlaylistDetailScreen
import dev.okarin.azurose.ui.screens.PlaylistsScreen
import dev.okarin.azurose.ui.screens.SearchScreen
import dev.okarin.azurose.ui.screens.SettingsScreen
import dev.okarin.azurose.ui.screens.SmartPlaylistEditorScreen
import dev.okarin.azurose.ui.screens.TagEditorScreen
import dev.okarin.azurose.ui.stats.RecapOverlay
import dev.okarin.azurose.ui.stats.StatsScreen
import dev.okarin.azurose.ui.theme.AzuroseTheme
import dev.okarin.azurose.ui.theme.Dimens
import dev.okarin.azurose.ui.theme.LocalMotionEnabled
import dev.okarin.azurose.ui.theme.ThemePrefs
import dev.okarin.azurose.ui.theme.animatedTheme
import dev.okarin.azurose.ui.theme.rememberSystemAnimationsOn
import dev.okarin.azurose.ui.theme.resolveTheme
import uniffi.azurose_ffi.AzuroseEngine

/** The app shell: current screen, floating mini-bar, Material 3 navigation bar, full-screen player. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AzuroseShell(
    engine: AzuroseEngine,
    library: LibraryViewModel,
    collections: CollectionsViewModel,
    stats: StatsViewModel,
    onFolderPicked: (Uri) -> Unit,
) {
    val nav = rememberSaveable(saver = NavState.Saver) { NavState() }
    val actions = rememberScanActions(library, onFolderPicked)
    val env = remember(engine, library, collections, stats, nav, actions) {
        UiEnv(
            engine,
            (library.getApplication<android.app.Application>() as dev.okarin.azurose.AzuroseApp).player,
            library,
            collections,
            stats,
            nav,
            actions.scan,
            actions.addFolder,
        )
    }
    val target by library.accent.collectAsStateWithLifecycle()

    BackHandler(enabled = nav.playerOpen || nav.canPop || nav.tab != Tab.Library) { nav.back() }

    val playerState = PlaybackHub.state.collectAsStateWithLifecycle()
    val nowPlayingId by remember { derivedStateOf { playerState.value?.current?.id } }
    val hasTrack = nowPlayingId != null
    val isPlaying by PlaybackHub.isPlaying.collectAsStateWithLifecycle()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val powerSave = rememberPowerSaveMode()
    val motionEnabled = !powerSave && rememberSystemAnimationsOn()
    val likedIds = collections.liked.collectAsStateWithLifecycle()
    val settings by library.settings.collectAsStateWithLifecycle()
    val collectionsRefreshTick by library.collectionsRefreshTick.collectAsStateWithLifecycle()
    LaunchedEffect(collectionsRefreshTick) {
        if (collectionsRefreshTick > 0) collections.reload()
    }
    LaunchedEffect(settings?.scanOnStartup) {
        if (settings?.scanOnStartup == true && LibraryViewModel.claimStartupScan()) actions.scan()
    }
    // The Stats tab exists only while listening history is recorded (default on, like desktop).
    val statsTab = settings?.listeningStats ?: true
    LaunchedEffect(statsTab) {
        if (!statsTab && nav.tab == Tab.Stats) nav.selectTab(Tab.Library)
    }
    // A finished month / year is offered once when the app comes to the front.
    LaunchedEffect(isResumed, settings?.recapPopups, statsTab) {
        if (isResumed && statsTab && settings?.recapPopups == true) stats.checkRecapDue()
    }
    // Until settings are loaded, keep the color scheme from the last run so cold start does not flash.
    val context = LocalContext.current
    val savedScheme = remember { ThemePrefs.read(context) }
    val colorScheme = settings?.colorScheme ?: savedScheme
    LaunchedEffect(colorScheme) { ThemePrefs.write(context, colorScheme) }

    val systemDark = isSystemInDarkTheme()
    val wantedTheme = remember(colorScheme, systemDark, target) {
        resolveTheme(
            colorScheme = colorScheme,
            systemDark = systemDark,
            cover = target,
        )
    }
    val theme = animatedTheme(wantedTheme, motionEnabled)
    var playerDragged by remember { mutableStateOf(false) }
    // The full-screen player is drawn over dark artwork: keep system bar icons light while resting,
    // and follow the chrome theme as soon as drag-to-dismiss reveals the shell underneath.
    SystemBarAppearance(lightBars = !theme.isDark && (!nav.playerOpen || playerDragged))

    AzuroseTheme(theme, target.glow, motionEnabled) {
        CompositionLocalProvider(
            LocalEnv provides env,
            LocalNowPlayingId provides nowPlayingId,
            LocalLikedIds provides likedIds,
            LocalPowerSaveMode provides powerSave,
            // Shell pulses (rows, mini-bar marquee) stop while backgrounded or covered by the player.
            LocalIsPlaying provides (isPlaying && isResumed && !nav.playerOpen),
            LocalMotionEnabled provides motionEnabled,
        ) {
            // Height of the mini-bar + bottom navigation (incl. the navigation-bar inset). The keyboard
            // overlaps this chrome rather than pushing it up, so the content must only pad for the
            // part of the keyboard that really covers it (screens apply `imePadding()` themselves).
            var chromeHeightPx by remember { mutableIntStateOf(0) }
            val chromeHeight = with(LocalDensity.current) { chromeHeightPx.toDp() }
            val overlayOpen = nav.playerOpen
            val scheme = MaterialTheme.colorScheme
            val motionScheme = MaterialTheme.motionScheme

            Box(Modifier.fillMaxSize().background(scheme.background)) {
                // While an overlay is visibly open, the shell underneath must not be reachable by TalkBack or Switch Access.
                Column(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                        .then(if (overlayOpen) Modifier.clearAndSetSemantics {} else Modifier),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .consumeWindowInsets(PaddingValues(bottom = chromeHeight)),
                    ) { Content(nav) }
                    Column(Modifier.onSizeChanged { chromeHeightPx = it.height }) {
                        if (hasTrack) MiniBar(onExpand = { nav.playerOpen = true })
                        // The tag editor is a focused sub-flow: switching tabs mid-save would dispose it.
                        if (nav.current !is Route.TagEditor) BottomNav(nav, statsTab) else NavigationBarSpacer()
                    }
                }
                AnimatedVisibility(
                    visible = nav.playerOpen,
                    enter = playerEnterTransition(motionScheme, motionEnabled),
                    exit = playerExitTransition(motionScheme, motionEnabled),
                ) {
                    CompositionLocalProvider(LocalIsPlaying provides (isPlaying && isResumed)) {
                        NowPlayingScreen(
                            onClose = { nav.playerOpen = false },
                            onDragProgress = { playerDragged = it },
                        )
                    }
                }
                RecapOverlay()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Content(nav: NavState) {
    val route = nav.current
    // Each screen keeps its saved state (scroll position, text fields) while it is not shown, so
    // going back from an album returns to the same place in the library.
    val holder = rememberSaveableStateHolder()
    // Saved state of detail screens that were popped is dropped; tab roots stay for tab switches.
    val live = nav.routeKeys()
    val seen = remember { HashSet<String>() }
    LaunchedEffect(live) {
        poppedRouteKeys(seen, live).forEach(holder::removeState)
        seen.clear()
        seen.addAll(live)
    }
    val motionEnabled = LocalMotionEnabled.current
    val motionScheme = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = ScreenKey(route, nav.tab, nav.depth),
        transitionSpec = {
            val move = when {
                initialState.tab != targetState.tab -> ScreenMove.Switch
                targetState.depth > initialState.depth -> ScreenMove.Push
                targetState.depth < initialState.depth -> ScreenMove.Pop
                else -> ScreenMove.Switch
            }
            screenTransform(move, motionScheme, motionEnabled)
        },
        contentKey = { it.saveKey },
        label = "screen",
    ) { key ->
        val r = key.route
        val tab = key.tab
        holder.SaveableStateProvider(key = key.saveKey) {
            when (r) {
                is Route.Album -> AlbumDetailScreen(r.key)
                is Route.Artist -> ArtistDetailScreen(r.name)
                is Route.Playlist -> PlaylistDetailScreen(r.kind)
                is Route.SmartEditor -> SmartPlaylistEditorScreen(r.id)
                is Route.TagEditor -> TagEditorScreen(r.target)
                null -> when (tab) {
                    Tab.Library -> LibraryScreen()
                    Tab.Playlists -> PlaylistsScreen()
                    Tab.Search -> SearchScreen()
                    Tab.Stats -> StatsScreen()
                    Tab.Settings -> SettingsScreen()
                }
            }
        }
    }
}

/** What the content area shows: the [route] on top of [tab]'s stack, [depth] routes deep. */
private data class ScreenKey(val route: Route?, val tab: Tab, val depth: Int) {
    val saveKey: String get() = if (route == null) "tab:${tab.name}" else encodeRoute(route)
}

@Composable
private fun BottomNav(nav: NavState, statsTab: Boolean) {
    val tabs = remember(statsTab) { Tab.entries.filter { statsTab || it != Tab.Stats } }
    NavigationBar(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        tabs.forEach { tab ->
            val icon = when (tab) {
                Tab.Library -> AppIcons.Album
                Tab.Playlists -> AppIcons.QueueMusic
                Tab.Search -> AppIcons.Search
                Tab.Stats -> AppIcons.BarChart
                Tab.Settings -> AppIcons.Tune
            }
            NavigationBarItem(
                selected = nav.tab == tab,
                onClick = { nav.selectTab(tab) },
                icon = {
                    // The label right below names the tab; a second description would be read twice.
                    Icon(icon, contentDescription = null, modifier = Modifier.size(Dimens.IconMd))
                },
                label = {
                    Text(
                        tab.label,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

/** Dark status / navigation bar icons over light surfaces, light ones otherwise. */
@Composable
private fun SystemBarAppearance(lightBars: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val activity = androidx.activity.compose.LocalActivity.current
    SideEffect {
        val window = (activity ?: view.context as? android.app.Activity)?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        if (controller.isAppearanceLightStatusBars != lightBars) controller.isAppearanceLightStatusBars = lightBars
        if (controller.isAppearanceLightNavigationBars != lightBars) controller.isAppearanceLightNavigationBars = lightBars
    }
}

/** Keeps the bottom navigation-bar inset (and its backdrop) when the navigation bar itself is hidden. */
@Composable
private fun NavigationBarSpacer() {
    Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).navigationBarsPadding())
}
