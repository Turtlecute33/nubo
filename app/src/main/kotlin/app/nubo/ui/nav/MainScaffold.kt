package app.nubo.ui.nav

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.Scene
import androidx.navigation3.ui.NavDisplay
import app.nubo.app
import app.nubo.ui.Icons
import app.nubo.ui.transfers.TransferNotices
import app.nubo.util.Format

private class TabInfo(val tab: Tab, val label: String, val icon: ImageVector, val selected: ImageVector)

private val allTabs = listOf(
    TabInfo(Tab.HOME, "Home", Icons.Home, Icons.HomeFill),
    TabInfo(Tab.DRIVE, "Drive", Icons.Cloud, Icons.CloudFill),
    TabInfo(Tab.PHOTOS, "Photos", Icons.PhotoLibrary, Icons.PhotoLibrary),
    TabInfo(Tab.NOTES, "Notes", Icons.StickyNote, Icons.StickyNote),
    TabInfo(Tab.CHATS, "Chats", Icons.Chat, Icons.Chat),
    TabInfo(Tab.ME, "Me", Icons.AccountCircle, Icons.AccountCircleFill),
)

/**
 * The tabs, each with its own back stack. The state of a tab (scroll places, open dialogs) stays while
 * another tab shows. Full-screen routes hide the tab bar.
 */
@Composable
fun MainScaffold(nav: Navigator, snackbar: SnackbarHostState) {
    val app = LocalContext.current.app
    val haptics = LocalHapticFeedback.current
    val holder = rememberSaveableStateHolder()
    val full = nav.current is Route.FullScreen
    // The keyboard covers the tab bar: hide the bar then, so that a screen pads for the keyboard only (review 92).
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val keyboard by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val bar = !full && !keyboard
    val settings by app.prefs.state.collectAsStateWithLifecycle()
    val tabs = remember(settings.notesTab, settings.chatsTab) {
        allTabs.filter { (it.tab != Tab.NOTES || settings.notesTab) && (it.tab != Tab.CHATS || settings.chatsTab) }
    }
    // The user turned off the tab that shows: go to Home.
    LaunchedEffect(tabs) { if (tabs.none { it.tab == nav.tab }) nav.select(Tab.HOME) }
    // Six tabs: only the label of the selected tab, so that the labels do not cut on a narrow phone.
    val labels = tabs.size <= 5

    TransferNotices(nav)

    // Back on the root of another tab goes to Home; on Home's root the system closes the app.
    BackHandler(enabled = nav.backStack.size == 1 && nav.tab != Tab.HOME) { nav.select(Tab.HOME) }

    val motion = MaterialTheme.motionScheme
    val tabFade = remember(motion) { motion.defaultEffectsSpec<Float>() } // review 102
    Box(Modifier.fillMaxSize()) {
        androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
            // The tab bar takes the navigation bar inset: the screens above it must not add it again, or their
            // add button floats too high (review 86).
            Box(Modifier.weight(1f).then(if (!bar) Modifier else Modifier.consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)))) {
                // In landscape the navigation bar or a camera hole can be at the side.
                val sides = if (full) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                Crossfade(nav.tab, sides, animationSpec = tabFade, label = "tab") { tab ->
                    holder.SaveableStateProvider(tab.name) { TabStack(nav, tab) }
                }
                TransferPill(
                    visible = !full && nav.current != Route.Transfers,
                    onClick = { nav.go(Route.Transfers) },
                    modifier = Modifier.align(Alignment.BottomStart).padding(16.dp),
                )
                // Above the navigation bar in the full-screen viewer; above the tab bar the inset is consumed (review 85).
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 8.dp))
            }
            AnimatedVisibility(bar, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
                NavigationBar {
                    tabs.forEach { t ->
                        val selected = nav.tab == t.tab
                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                nav.select(t.tab)
                            },
                            // A hidden label: the icon gets the name, so that a screen reader can say the tab.
                            icon = { Icon(if (selected) t.selected else t.icon, if (labels || selected) null else t.label) },
                            label = { Text(t.label) },
                            alwaysShowLabel = labels,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TabStack(nav: Navigator, tab: Tab) {
    val forward = sharedAxis<Scene<Route>>(forward = true)
    val backward = sharedAxis<Scene<Route>>(forward = false)
    NavDisplay(
        backStack = nav.stack(tab),
        onBack = nav::back,
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
        transitionSpec = forward,
        popTransitionSpec = backward,
        predictivePopTransitionSpec = { backward() },
        entryProvider = { route -> NavEntry(route, contentKey = route.toString()) { RouteContent(it, isRoot = it == tab.root) } },
    )
}

private typealias Transition<S> = AnimatedContentTransitionScope<S>.() -> ContentTransform

/** Material shared-axis X with the theme's expressive motion: a short slide plus a cross-fade. */
@Composable
private fun <S> sharedAxis(forward: Boolean): Transition<S> {
    val motion = MaterialTheme.motionScheme
    val slide = motion.defaultSpatialSpec<IntOffset>()
    val fadeIn = motion.defaultEffectsSpec<Float>()
    val fadeOut = motion.fastEffectsSpec<Float>()
    val sign = if (forward == (LocalLayoutDirection.current == LayoutDirection.Ltr)) 1 else -1
    val offset = sign * with(LocalDensity.current) { 48.dp.roundToPx() }
    return {
        (slideInHorizontally(slide) { offset } + fadeIn(fadeIn)) togetherWith
            (slideOutHorizontally(slide) { -offset } + fadeOut(fadeOut))
    }
}

/** A small floating progress for running transfers; opens the Transfers screen. */
@Composable
private fun TransferPill(visible: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val transfers = LocalContext.current.app.transfers
    val list by transfers.list.collectAsStateWithLifecycle()
    val s = remember(list) { transfers.summary(list) }
    AnimatedVisibility(
        visible = visible && s.active > 0,
        modifier = modifier,
        enter = scaleIn() + fadeIn() + slideInVertically { it },
        exit = scaleOut() + fadeOut() + slideOutVertically { it },
    ) {
        Surface(onClick = onClick, shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer, shadowElevation = 6.dp) {
            Row(Modifier.padding(start = 6.dp, end = 14.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(contentAlignment = Alignment.Center) {
                    CircularWavyProgressIndicator(progress = { s.progress }, modifier = Modifier.size(36.dp))
                    Icon(if (s.uploads * 2 >= s.active) Icons.ArrowUpward else Icons.ArrowDownward, null, Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                val text = "${(s.progress * 100).toInt()}%" + if (s.speed > 0) " · ${Format.speed(s.speed)}" else ""
                Text(text, Modifier.semantics { contentDescription = "Transfers, $text" }, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
