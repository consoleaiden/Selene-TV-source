package org.moontechlab.selenetv.screen

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.delay
import androidx.compose.ui.tooling.preview.Devices
import androidx.compose.ui.tooling.preview.Preview
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavDestination.Companion.hasRoute
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.moontechlab.selenetv.model.AggregatedSearchResult
import org.moontechlab.selenetv.model.VideoInfo
import org.moontechlab.selenetv.screen.player.LivePlayerScreen
import org.moontechlab.selenetv.screen.tab.*
import org.moontechlab.selenetv.ui.AnimatedTabContent
import org.moontechlab.selenetv.ui.TabSwitcher
import org.moontechlab.selenetv.ui.TextMeasureProvider

@Composable
fun HomeScreen(navController: androidx.navigation.NavController) {
    val context = LocalContext.current
    
    // 当前选中的标签页
    var selectedTabId by remember { mutableStateOf("home") }

    var homeRefreshKey by remember { mutableIntStateOf(0) }

    // [18+ Tab] 显隐状态 = 服务端鉴权允许 且 设置页「显示 18+ 内容」开关开启。
    // 登录失效 / 未登录 / 无权限 / 本地模式 一律隐藏（查询失败按无权限处理）。
    // 设置开关即时生效：SettingsTab 切换时通过回调更新 adultContentEnabled。
    var serverAdultAllowed by remember { mutableStateOf(false) }
    var adultContentEnabled by remember {
        mutableStateOf(org.moontechlab.selenetv.service.AppDataService.isAdultContentEnabledSync())
    }
    val showAdultTab by remember { derivedStateOf { serverAdultAllowed && adultContentEnabled } }

    // 详情页作为覆盖层渲染（而非导航目的地），首页组合保持存活 → 数据与焦点不丢失。
    var detailEntry by remember { mutableStateOf<DetailEntry?>(null) }

    var liveLaunch by remember { mutableStateOf<org.moontechlab.selenetv.screen.player.LiveLaunch?>(null) }

    // 手机推送的播放页参数（null = 当前没有推送播放）
    var pushLaunch by remember { mutableStateOf<org.moontechlab.selenetv.screen.player.PlayerLaunch?>(null) }

    // 手机「一键推送」：收到请求立刻强制接管播放。
    // 关键点：先关掉详情页与直播页 —— 推送播放页是独立 Dialog，若下层还留着另一套播放器，
    // 两个实例会同时出声，且白占一个硬件解码器。
    val pushReq by org.moontechlab.selenetv.screen.player.PlaybackBus.request.collectAsState()
    LaunchedEffect(pushReq?.ts) {
        val req = pushReq ?: return@LaunchedEffect
        if (req.isValid) {
            detailEntry = null
            liveLaunch = null
            pushLaunch = buildPushLaunch(req)
        }
        // consume 必须放在所有状态写入之后：它会把 key（ts）变成 null，
        // 从而取消并重建本 LaunchedEffect，提前调用会让后面的赋值执行不到。
        org.moontechlab.selenetv.screen.player.PlaybackBus.consume()
    }

    // 详情关闭后把焦点确定性还原到来源卡片
    val detailReturn = remember { DetailReturnFocusState() }

    // 每次返回 HomeRoute 时自增，让 Tab 重拉数据（例如从 Login 返回）
    // drop(1) 跳过初始发射，避免启动时 homeRefreshKey 被 0→1 触发 HomeTab 二次加载
    LaunchedEffect(navController) {
        navController.currentBackStackEntryFlow
            .drop(1)
            .collect { entry ->
                if (entry.destination.hasRoute<HomeRoute>()) {
                    homeRefreshKey++
                }
            }
    }

    // [18+ Tab] 每次进入/返回首页（含登录、退出登录后）重新查询 18+ 权限。
    // 未登录直接隐藏；已登录则走服务端 /api/adult/permission（401 会被当作无权限）。
    LaunchedEffect(homeRefreshKey) {
        serverAdultAllowed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                if (org.moontechlab.selenetv.service.AppDataService.isLocalModeSync() ||
                    !org.moontechlab.selenetv.service.AppDataService.isLoggedInSync()
                ) {
                    false
                } else {
                    org.moontechlab.selenetv.service.ApiService.getAdultPermission().allowed
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    // 权限丢失（退出登录/登录失效）时若正停留在 18+ tab，强制回首页
    LaunchedEffect(showAdultTab) {
        if (!showAdultTab && selectedTabId == "adult") {
            selectedTabId = "home"
        }
    }

    // 返回目标由被点击的 VideoCard 自行记录（setTarget），保证 key 唯一且与匹配一致
    val openDetail: (VideoInfo) -> Unit = remember {
        { video ->
            detailEntry = detailEntryFor(video)
        }
    }

    val openDetailFromSearch: (AggregatedSearchResult) -> Unit = remember {
        { agg ->
            detailEntry = DetailEntry.SearchAggregate(agg)
        }
    }

    // 为每个 Tab 创建 FocusRequester (指向各 Tab 的分类筛选器)
    val searchFocusRequester = remember { FocusRequester() }
    val homeTabFocusRequester = remember { FocusRequester() }
    val movieCategoryFocusRequester = remember { FocusRequester() }
    val tvCategoryFocusRequester = remember { FocusRequester() }
    val animeCategoryFocusRequester = remember { FocusRequester() }
    val showCategoryFocusRequester = remember { FocusRequester() }
    val liveFocusRequester = remember { FocusRequester() }
    val adultFocusRequester = remember { FocusRequester() }
    val settingsFocusRequester = remember { FocusRequester() }
    
    // TabSwitcher 的 FocusRequester
    val tabSwitcherFocusRequester = remember { FocusRequester() }

    // 关闭详情覆盖层后用于把焦点还原到来源卡片：包裹全部 Tab 内容，
    // 其 focusRestorer 会恢复上次聚焦的后代（即用户点进详情前的那张卡片）。
    val contentRestoreFocusRequester = remember { FocusRequester() }
    
    // 协程作用域
    val coroutineScope = rememberCoroutineScope()
    
    // 共享的滚动状态，用于让 TabSwitcher 跟随滚动
    val scrollState = rememberScrollState()
    
    // 追踪焦点是否在 TabSwitcher 上
    var isTabSwitcherFocused by remember { mutableStateOf(true) }
    
    // 当焦点不在 TabSwitcher 时，拦截返回键，滚动到顶部并聚焦 TabSwitcher
    // （详情覆盖层打开时由 DetailScreen 自己的 BackHandler 处理，这里禁用）
    BackHandler(enabled = detailEntry == null && liveLaunch == null && pushLaunch == null && !isTabSwitcherFocused) {
        coroutineScope.launch {
            scrollState.animateScrollTo(0)
        }
        tabSwitcherFocusRequester.requestFocus()
    }

    // 当焦点在 TabSwitcher 且不在首页时，拦截返回键，切换到首页
    BackHandler(enabled = detailEntry == null && liveLaunch == null && pushLaunch == null && isTabSwitcherFocused && selectedTabId != "home") {
        selectedTabId = "home"
    }
    
    // 创建渐变背景
    val gradientBrush = Brush.verticalGradient(
        0.0f to Color(0xFF0a0a0a),
        0.4f to Color(0xFF1a1a1a),
        0.7f to Color(0xFF0f0f0f),
        1.0f to Color(0xFF050505)
    )

    // 关闭直播播放页后，把焦点还原到来源频道卡片（卡片挂了 detailReturn.requester）。
    // 现在焦点还原主要由 LiveContentSection 的 focusRestorer 在覆盖层关闭时直接落到目标卡完成；
    // 此处保留一次延时兜底请求，应对 focusRestorer 偶发未命中。
    val restoreActiveTabFocus: () -> Unit = {
        try {
            detailReturn.requester.requestFocus()
        } catch (_: Exception) {
            try { contentRestoreFocusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    val closeDetail: () -> Unit = {
        detailEntry = null
        homeRefreshKey++
    }

    // 覆盖层关闭后（仅在曾打开过详情时），待滑出动画推进再恢复首页焦点。
    // 避免在 App 启动时（detailRoute 初始即为 null）抢走 TabSwitcher 的初始焦点。
    var hadDetailOpen by remember { mutableStateOf(false) }
    var hadLiveOpen by remember { mutableStateOf(false) }

    // 详情页「去搜索」：关闭详情覆盖层、切到搜索 Tab，并把片名作为初始查询交给 SearchTab。
    var pendingSearchQuery by remember { mutableStateOf<String?>(null) }
    val goToSearch: (String) -> Unit = { query ->
        pendingSearchQuery = query
        hadDetailOpen = false // 跳过详情关闭后的来源卡片焦点还原，焦点交给搜索流程
        detailEntry = null
        selectedTabId = "search"
    }

    LaunchedEffect(detailEntry) {
        if (detailEntry != null) {
            hadDetailOpen = true
        } else if (hadDetailOpen) {
            hadDetailOpen = false
            // 还原窗口内暂停各行的「获得焦点即跳第一张」，避免把精确还原弹回第一张
            detailReturn.restoreInProgress = true
            detailReturn.targetFocused = false
            // 覆盖层滑出(280ms)结束、详情释放焦点的时刻有帧抖动，单次固定延时还原偶发失败
            // （详情仍占用焦点时 requestFocus 被拒，表现为焦点掉到筛选行）。在一段窗口内重试，
            // 直到来源卡片真正拿到焦点（markFocused 置位）为止。
            if (detailReturn.targetKey != null) {
                var attempts = 0
                while (!detailReturn.targetFocused && attempts < 24) {
                    delay(50)
                    if (detailReturn.targetFocused) break
                    try { detailReturn.requester.requestFocus() } catch (_: Exception) {}
                    attempts++
                }
            }
            // 始终未还原（无目标卡片，或其所在行已被回收）→ 回退到内容包裹层 focusRestorer
            if (!detailReturn.targetFocused) {
                delay(50)
                try { contentRestoreFocusRequester.requestFocus() } catch (_: Exception) {}
            }
            delay(250)
            detailReturn.restoreInProgress = false
        }
    }

    LaunchedEffect(liveLaunch) {
        if (liveLaunch != null) {
            hadLiveOpen = true
        } else if (hadLiveOpen) {
            hadLiveOpen = false
            delay(300)
            // 焦点还原主要由 LiveContentSection 的 focusRestorer 在覆盖层关闭时完成；
            // 这里做一次延时兜底，目标卡不在组合中时回退到内容包裹层、再退到筛选行。
            try {
                restoreActiveTabFocus()
            } catch (_: Exception) {
                try { liveFocusRequester.requestFocus() } catch (_: Exception) {}
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    // 仅在首页内容内提供还原状态（不含详情覆盖层，避免播放源卡片误匹配）
    CompositionLocalProvider(LocalDetailReturnFocus provides detailReturn) {
    TextMeasureProvider {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(brush = gradientBrush)
        ) {
            // 根据 selectedTabId 显示对应的内容页面（带动画）
            // TabSwitcher 作为 header 不参与动画，但会跟随滚动
            AnimatedTabContent(
            selectedTabId = selectedTabId,
            scrollState = scrollState,
            modifier = Modifier.fillMaxSize(),
            header = {
                TabSwitcher(
                    selectedTabId = selectedTabId,
                    showAdultTab = showAdultTab,
                    onTabSelected = { tabId -> selectedTabId = tabId },
                    onNavigateDown = { currentTab ->
                        when (currentTab) {
                            "search" -> searchFocusRequester.requestFocus()
                            "home" -> homeTabFocusRequester.requestFocus()
                            "movies" -> movieCategoryFocusRequester.requestFocus()
                            "series" -> tvCategoryFocusRequester.requestFocus()
                            "anime" -> animeCategoryFocusRequester.requestFocus()
                            "show" -> showCategoryFocusRequester.requestFocus()
                            "live" -> liveFocusRequester.requestFocus()
                            "adult" -> adultFocusRequester.requestFocus()
                            "settings" -> settingsFocusRequester.requestFocus()
                        }
                    },
                    onBackPressed = {
                        // 在首页 Tab 按返回键退出 app
                        (context as? Activity)?.finish()
                    },
                    focusRequester = tabSwitcherFocusRequester,
                    onFocusChanged = { hasFocus -> isTabSwitcherFocused = hasFocus }
                )
            }
        ) { currentTabId ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(contentRestoreFocusRequester)
                    .focusGroup()
                    .focusRestorer(),
            ) {
            when (currentTabId) {
                "search" -> SearchTab(
                    focusRequester = searchFocusRequester,
                    scrollState = scrollState,
                    onOpenDetail = openDetailFromSearch,
                    initialQuery = pendingSearchQuery,
                    onInitialQueryConsumed = { pendingSearchQuery = null },
                )
                "home" -> HomeTab(
                    focusRequester = homeTabFocusRequester,
                    scrollState = scrollState,
                    onVideoSelected = openDetail,
                    homeRefreshKey = homeRefreshKey,
                )
                "movies" -> MovieTab(
                    categoryFocusRequester = movieCategoryFocusRequester,
                    scrollState = scrollState,
                    onVideoSelected = openDetail,
                )
                "series" -> TvTab(
                    categoryFocusRequester = tvCategoryFocusRequester,
                    scrollState = scrollState,
                    onVideoSelected = openDetail,
                )
                "anime" -> AnimeTab(
                    categoryFocusRequester = animeCategoryFocusRequester,
                    scrollState = scrollState,
                    onVideoSelected = openDetail,
                )
                "show" -> ShowTab(
                    categoryFocusRequester = showCategoryFocusRequester,
                    scrollState = scrollState,
                    onVideoSelected = openDetail,
                )
                "live" -> LiveTab(
                    focusRequester = liveFocusRequester,
                    scrollState = scrollState,
                    onChannelClick = { liveLaunch = it },
                )
                "adult" -> AdultTab(
                    focusRequester = adultFocusRequester,
                    scrollState = scrollState,
                    onVideoSelected = openDetail,
                )
                "settings" -> key(homeRefreshKey) {
                    SettingsTab(
                        focusRequester = settingsFocusRequester,
                        scrollState = scrollState,
                        onShowLoginScreen = {
                            navController.navigate(LoginRoute)
                        },
                        onAdultContentSettingChanged = { enabled ->
                            adultContentEnabled = enabled
                        }
                    )
                }
            }
            }
        }
        }
    }
    }

        // 详情覆盖层：从右侧滑入、滑出（#2）。首页内容保持在底层不被销毁（#3）。
        // 在动画退出期间保留最后一次的 route，避免内容提前消失。
        val retainedDetailEntry = remember { mutableStateOf<DetailEntry?>(null) }
        detailEntry?.let { retainedDetailEntry.value = it }
        AnimatedVisibility(
            visible = detailEntry != null,
            enter = slideInHorizontally(
                animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
                initialOffsetX = { fullWidth -> fullWidth },
            ),
            exit = slideOutHorizontally(
                animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                targetOffsetX = { fullWidth -> fullWidth },
            ),
        ) {
            retainedDetailEntry.value?.let { entry ->
                DetailScreen(entry = entry, onBack = closeDetail, onGoToSearch = goToSearch)
            }
        }

        val retainedLiveLaunch = remember { mutableStateOf<org.moontechlab.selenetv.screen.player.LiveLaunch?>(null) }
        liveLaunch?.let { retainedLiveLaunch.value = it }
        AnimatedVisibility(
            visible = liveLaunch != null,
            enter = slideInHorizontally(
                animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
                initialOffsetX = { fullWidth -> fullWidth },
            ),
            exit = slideOutHorizontally(
                animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                targetOffsetX = { fullWidth -> fullWidth },
            ),
        ) {
            retainedLiveLaunch.value?.let { launch ->
                LivePlayerScreen(launch = launch, onExit = { liveLaunch = null })
            }
        }

        // 手机推送播放层：用 Dialog 建立独立焦点域（照 DetailScreen 里播放页的写法）。
        // 不能直接作为 Box 的兄弟节点 —— 首页根是 focusGroup(exit=Cancel)，兄弟节点抢不到焦点，
        // 方向键会全部失效；Dialog 是独立窗口，焦点天然隔离。
        // dismissOnBackPress=false：返回键的分层逻辑（收面板 / 隐控制条 / 二次确认退出）
        // 由 PlayerScreen 自己的 BackHandler 处理，不让 Dialog 默认消费掉。
        pushLaunch?.let { launch ->
            androidx.compose.ui.window.Dialog(
                onDismissRequest = { pushLaunch = null },
                properties = androidx.compose.ui.window.DialogProperties(
                    usePlatformDefaultWidth = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                ),
            ) {
                // key(launch)：换一条推送时重建 PlayerScreen。否则 remember 住的 controller
                // 会沿用旧实例（VideoPlayer 的 remember 没有 key），画面不会切到新链接。
                key(launch) {
                    org.moontechlab.selenetv.screen.player.PlayerScreen(
                        launch = launch,
                        onExit = { pushLaunch = null },
                    )
                }
            }
        }
    }
}

/**
 * 把手机推送请求合成为「单源单集」的播放页参数，直接复用现有 [org.moontechlab.selenetv.screen.player.PlayerScreen]。
 *
 * 用合成 SearchResult 而不是给播放页加一套「外部链接」分支，是为了让播放页内部的
 * 进度条 / 焦点模型 / 面板逻辑完全不用改 —— 单源单集时换源托盘只有一个选项、
 * 「下一集」自动禁用，天然退化成"只能播这一个链接"。
 *
 * source 固定 "push"：PlayProgressReporter 据此跳过播放记录落库，避免手机推来的内容
 * 混进历史与收藏。
 */
private fun buildPushLaunch(
    req: org.moontechlab.selenetv.model.PushRequest,
): org.moontechlab.selenetv.screen.player.PlayerLaunch {
    val title = req.title.ifBlank { "手机推送" }
    val item = org.moontechlab.selenetv.model.SearchResult(
        id = "push_${req.ts}",
        title = title,
        poster = req.poster,
        episodes = listOf(req.url),
        episodesTitles = listOf("推送"),
        source = org.moontechlab.selenetv.screen.player.PUSH_SOURCE,
        sourceName = "手机推送",
    )
    return org.moontechlab.selenetv.screen.player.PlayerLaunch(
        title = title,
        heroInfo = null,
        sources = listOf(item),
        selectedSourceKey = org.moontechlab.selenetv.screen.detail.sourceKey(item),
        episodeIndex = 0,
        startPositionMs = req.positionMs.coerceAtLeast(0L),
        // 推送的是一次性链接，真实时长由播放器回填，这里只给播放页的初始占位值
        durationMs = 45 * 60 * 1000L,
        tmdbRef = null,
        userAgent = req.userAgent,
    )
}

@Preview(device = Devices.TV_1080p)
@Composable
fun HomeScreenPreview() {
    HomeScreen(navController = androidx.navigation.compose.rememberNavController())
}
