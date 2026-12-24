package de.ytab.app

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

val Page.symbol: ImageVector
    @Composable
    get() =
        when (this) {
            Page.LIVE -> Icons.Default.LiveTv
            Page.GROUP -> Icons.Default.Folder
            Page.FEED -> Icons.Default.Subscriptions
            Page.SUBSCRIPTIONS -> ImageVector.vectorResource(R.drawable.ic_subscribed_channels)
            Page.LISTS -> Icons.AutoMirrored.Filled.PlaylistPlay
            Page.SAVED -> Icons.Default.Bookmark
            Page.HISTORY -> Icons.Default.History
            Page.DOWNLOADS -> Icons.Default.Download
            Page.SETTINGS -> Icons.Default.Settings
            Page.ABOUT -> Icons.Default.Info
            Page.DONATE -> Icons.Default.Favorite
            Page.MODULES -> Icons.Default.Widgets
            Page.LICENSES -> Icons.Default.Description
            Page.QUEUE -> Icons.AutoMirrored.Filled.QueueMusic
            Page.PLAYLIST -> Icons.AutoMirrored.Filled.PlaylistPlay
            Page.CHANNEL -> Icons.Default.AccountCircle
            Page.SEARCH -> Icons.Default.Search
        }

@Composable
fun Action(icon: ImageVector, label: Int, modifier: Modifier = Modifier, click: () -> Unit) {
    IconButton(onClick = click, modifier = modifier) { Icon(icon, stringResource(label)) }
}

// Material uses separate spatial and fast effect specifications for opening and closing.
// Scope the shared timing to the drawer so it never changes switches, dialogs or the player.
private object DrawerMotion : MotionScheme by MotionScheme.standard() {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = navigationTween()

    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = navigationTween()
}

@Composable
private fun HomeDrawer(
    state: DrawerState,
    gesturesEnabled: Boolean,
    drawerContent: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val inheritedMotion = MaterialTheme.motionScheme
    MaterialTheme(motionScheme = DrawerMotion) {
        ModalNavigationDrawer(
            drawerState = state,
            gesturesEnabled = gesturesEnabled,
            drawerContent = drawerContent,
        ) {
            MaterialTheme(motionScheme = inheritedMotion, content = content)
        }
    }
}

@Composable
fun Home(vm: MainModel, pip: Boolean, popup: () -> Unit) {
    val now by vm.playing.collectAsStateWithLifecycle()
    val session by vm.session.collectAsStateWithLifecycle()
    vm.progress.Observe(vm, now)
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val page = vm.current.page
    var backProgress by remember { mutableFloatStateOf(0f) }
    BackHandler(enabled = vm.canBack && !drawer.isOpen) { vm.back() }
    PredictiveBackHandler(enabled = vm.expanded && !drawer.isOpen) { gesture ->
        try {
            val minimize = !vm.full && session?.hasPreviousVideo != true
            gesture.collect { if (minimize) backProgress = it.progress }
            vm.back()
        } catch (_: CancellationException) {
            // The player remains attached when the user cancels the gesture.
        } finally {
            backProgress = 0f
        }
    }
    LaunchedEffect(vm.message) {
        vm.message?.let {
            snack.showSnackbar(it)
            vm.message = null
        }
    }

    HomeDrawer(
        state = drawer,
        gesturesEnabled = !vm.expanded && !pip && (drawer.isOpen || page == Page.LIVE),
        drawerContent = {
            val drawerColor =
                MaterialTheme.colorScheme.surface.let {
                    if (it == Color.Black) Color(0xff0e0e0e) else it
                }
            ModalDrawerSheet(
                drawerState = drawer,
                modifier = Modifier.width(310.dp),
                drawerShape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp),
                drawerContainerColor = drawerColor,
                drawerTonalElevation = 0.dp,
                windowInsets =
                    WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
                    ),
            ) {
                Row(
                    Modifier.fillMaxWidth()
                        .background(Brand)
                        .statusBarsPadding()
                        .padding(horizontal = 10.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(R.drawable.mark),
                        null,
                        Modifier.size(76.dp),
                        tint = Color.White,
                    )
                    Text(
                        stringResource(R.string.app_name),
                        Modifier.padding(start = 2.dp),
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 23.sp,
                    )
                }
                Column(Modifier.scrollWithFade(drawerColor).padding(vertical = 8.dp)) {
                    Page.entries.take(Page.ABOUT.ordinal + 1).forEach { target ->
                        if (target == Page.HISTORY || target == Page.SETTINGS)
                            HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        Row(
                            Modifier.fillMaxWidth()
                                .selectable(selected = page == target, role = Role.Tab) {
                                    // Start both motions on the same frame. Waiting for close()
                                    // would briefly uncover the previous destination.
                                    if (drawer.targetValue == DrawerValue.Closed) return@selectable
                                    if (page != target) vm.go(target)
                                    scope.launch { drawer.close() }
                                }
                                .background(
                                    if (page == target) MaterialTheme.colorScheme.primary.copy(.12f)
                                    else Color.Transparent
                                )
                                .padding(horizontal = 24.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                target.symbol,
                                null,
                                tint =
                                    if (page == target) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                stringResource(target.title),
                                Modifier.padding(start = 28.dp),
                                fontSize = 15.sp,
                            )
                        }
                    }
                }
            }
        },
    ) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            val insets = if (pip || vm.full) MiniPlayerInsets() else rememberMiniPlayerInsets()
            val distance =
                with(androidx.compose.ui.platform.LocalDensity.current) { 64.dp.roundToPx() }
            if (!pip && !vm.full) {
                val state = rememberSaveableStateHolder()
                AnimatedContent(
                    targetState = vm.screen,
                    modifier =
                        Modifier.fillMaxSize()
                            .then(
                                if (vm.expanded && now.video != null)
                                    Modifier.clearAndSetSemantics {}
                                else Modifier
                            )
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)
                            )
                            .padding(
                                bottom =
                                    if (now.video != null) MiniPlayerHeight
                                    else maxOf(insets.start, insets.end).coerceAtMost(8.dp)
                            ),
                    contentKey = { owner ->
                        when {
                            owner.route.page.isRoot -> Page.LIVE
                            owner.route.page == Page.SEARCH -> Page.SEARCH
                            else -> owner
                        }
                    },
                    transitionSpec = {
                        val sign = if (vm.returning) -1 else 1
                        val shift = navigationTween<IntOffset>()
                        (fadeIn(navigationTween()) +
                                slideInHorizontally(shift) { sign * minOf(distance, it / 7) })
                            .togetherWith(
                                fadeOut(navigationTween()) +
                                    slideOutHorizontally(shift) { -sign * minOf(distance, it / 7) }
                            )
                            .using(null)
                    },
                    label = "navigation",
                ) { owner ->
                    val menu = {
                        scope.launch { drawer.open() }
                        Unit
                    }
                    val modifier =
                        if (owner === vm.screen) Modifier else Modifier.clearAndSetSemantics {}
                    Column(modifier.fillMaxSize()) {
                        if (owner.route.page.isRoot)
                            state.SaveableStateProvider("tabs") {
                                MainTabs(vm, owner, drawer.isClosed, menu)
                            }
                        else {
                            Header(vm, owner, null, menu)
                            Browse(vm, owner, owner.route.page)
                        }
                    }
                }
            }
            if (session != null && now.video != null) {
                // Only a freshly opened player needs an entrance. Never crossfade two video
                // surfaces or restart this animation on a queue change, rotation or PiP switch.
                val entry = remember {
                    MutableTransitionState(!vm.expanded || pip || vm.full).apply {
                        targetState = true
                    }
                }
                AnimatedVisibility(
                    visibleState = entry,
                    enter =
                        fadeIn(navigationTween()) +
                            slideInVertically(navigationTween()) { minOf(distance, it / 7) },
                    exit = ExitTransition.None,
                    label = "playerEntry",
                ) {
                    Box(Modifier.fillMaxSize()) {
                        PlayerPane(vm, session!!, now, pip, popup, backProgress, insets)
                    }
                }
            }
            SnackbarHost(
                snack,
                Modifier.align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(
                        bottom = if (now.video != null && !vm.expanded) MiniPlayerHeight else 0.dp
                    ),
            )
        }
    }
    vm.shareTarget?.let { ShareDialog(vm, it) }
    vm.saveTo?.let { PlaylistDialog(vm, it) }
    vm.removeSaved?.let { RemoveBookmark(vm, it) }
    vm.downloadId?.let { id -> key(id) { DownloadDialog(vm, id) } }
    if (vm.castPicker.visible) {
        if (vm.castPicker.valid(now)) CastPicker(vm, now)
        else LaunchedEffect(Unit) { vm.castPicker.close() }
    }
}

@Composable
private fun MainTabs(vm: MainModel, owner: Screen, canSwipe: Boolean, menu: () -> Unit) {
    val page = owner.route.page
    val pager = rememberPagerState(initialPage = page.ordinal) { Page.SAVED.ordinal + 1 }
    LaunchedEffect(page, pager) {
        if (pager.settledPage != page.ordinal) {
            // A finger can interrupt the scroll. Cancel only the animation, never the observer.
            coroutineScope { launch { pager.animateToTab(page.ordinal) } }
        }
        snapshotFlow { pager.settledPage.takeUnless { pager.isScrollInProgress } }
            .collect { index ->
                // A new route can be committed before Compose cancels the previous observer.
                // Its initial settled page must not undo the newer navigation.
                if (
                    index != null &&
                        owner === vm.screen &&
                        owner.route.page == page &&
                        index != page.ordinal
                )
                    vm.go(Page.entries[index])
            }
    }
    Header(vm, owner, pager, menu)
    HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = canSwipe) { index ->
        Browse(vm, owner, Page.entries[index])
    }
}

@Composable
private fun Header(vm: MainModel, owner: Screen, pager: PagerState?, menu: () -> Unit) {
    val route = owner.route
    val page = route.page
    val actions = page !in Page.SETTINGS..Page.LICENSES
    var overflow by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    if (rename)
        PlaylistEditor(R.string.rename_list, route.title, { rename = false }) {
            vm.saveShelf(de.ytab.core.Shelf(route.key, route.title), it)
        }
    Surface(color = Brand, contentColor = Color.White, shadowElevation = 4.dp) {
        Column(
            Modifier.fillMaxWidth()
                .statusBarsPadding()
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
        ) {
            Row(
                Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (pager != null) Action(Icons.Default.Menu, R.string.menu, click = menu)
                else Action(Icons.AutoMirrored.Filled.ArrowBack, R.string.back) { vm.back() }
                if (page == Page.SEARCH) {
                    val focus = remember { FocusRequester() }
                    val keyboard = LocalSoftwareKeyboardController.current
                    BasicTextField(
                        vm.query,
                        Modifier.weight(1f).focusRequester(focus),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                        cursorBrush = SolidColor(Color.White),
                        lineLimits = TextFieldLineLimits.SingleLine,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        onKeyboardAction = {
                            vm.search()
                            keyboard?.hide()
                        },
                        decorator = { input ->
                            Box {
                                if (vm.query.text.isEmpty())
                                    Text(
                                        stringResource(R.string.search),
                                        color = Color.White.copy(.75f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                input()
                            }
                        },
                    )
                    LaunchedEffect(Unit) { if (vm.query.text.isBlank()) focus.requestFocus() }
                    Action(Icons.Default.Close, R.string.clear) {
                        vm.query.clearText()
                        focus.requestFocus()
                        keyboard?.show()
                    }
                } else {
                    Text(
                        owner.channel?.info?.name?.takeIf { it.isNotBlank() }
                            ?: route.title.ifBlank {
                                stringResource(
                                    pager?.let { Page.entries[it.targetPage].title } ?: page.title
                                )
                            },
                        Modifier.weight(1f).padding(start = 12.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (actions)
                        Action(Icons.Default.Search, R.string.search_short) { vm.go(Page.SEARCH) }
                }
                if (actions)
                    Box {
                        Action(Icons.Default.MoreVert, R.string.more) { overflow = true }
                        DropdownMenu(overflow, { overflow = false }) {
                            if (page == Page.CHANNEL) {
                                ChannelLinkActions(vm, route.key, { overflow = false }) {
                                    icon,
                                    label,
                                    action ->
                                    DropdownMenuItem(
                                        text = { Text(stringResource(label)) },
                                        leadingIcon = { Icon(icon, null) },
                                        onClick = action,
                                    )
                                }
                                HorizontalDivider()
                            }
                            if (page == Page.PLAYLIST && route.remote.isEmpty()) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.rename_list)) },
                                    leadingIcon = { Icon(Icons.Default.Edit, null) },
                                    onClick = {
                                        overflow = false
                                        rename = true
                                    },
                                )
                                HorizontalDivider()
                            }
                            listOf(Page.QUEUE, Page.HISTORY, Page.DOWNLOADS)
                                .filterNot { it == page }
                                .forEach { item ->
                                    DropdownMenuItem(
                                        text = { Text(stringResource(item.title)) },
                                        leadingIcon = { Icon(item.symbol, null) },
                                        onClick = {
                                            overflow = false
                                            vm.go(item)
                                        },
                                    )
                                }
                        }
                    }
            }
            if (pager != null)
                IconTabs(pager, Page.entries.take(pager.pageCount), { it.title }, { it.symbol })
        }
    }
}
