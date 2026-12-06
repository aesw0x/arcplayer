package com.aeswox.arcplayer

import android.content.Intent
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aeswox.arcplayer.cloud.CloudAuthStage
import com.aeswox.arcplayer.cloud.CloudProgress
import com.aeswox.arcplayer.cloud.CloudRepository
import com.aeswox.arcplayer.cloud.CloudSession
import com.aeswox.arcplayer.cloud.CloudVideoItem
import com.aeswox.arcplayer.cloud.DemoCatalog
import com.aeswox.arcplayer.cloud.DownloadEntry
import com.aeswox.arcplayer.cloud.DownloadNotifier
import com.aeswox.arcplayer.metadata.MediaCard
import com.aeswox.arcplayer.metadata.PlayOrder
import com.aeswox.arcplayer.tvserver.TvAddress
import com.aeswox.arcplayer.tvserver.TvPairing
import com.aeswox.arcplayer.tvserver.TvServerConfigStore
import com.aeswox.arcplayer.tvserver.TvServerService
import com.aeswox.arcplayer.tvserver.TvServerState
import com.aeswox.arcplayer.ui.animations.JellySkeleton
import com.aeswox.arcplayer.ui.animations.StaggeredListItem
import com.aeswox.arcplayer.ui.animations.jellyTabCrossSlide
import com.aeswox.arcplayer.ui.components.FrostedDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal enum class TvPage(val label: String) {
    HOME("Home"), SEARCH("Search"), LIBRARY("Library"), SETTINGS("Settings")
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun ArcTvApp(
    mode: TvShellMode = TvShellMode.TELEVISION,
    onPlaybackActive: (Boolean) -> Unit = {},
) {
    val television = mode == TvShellMode.TELEVISION
    val context = LocalContext.current
    val prefs = remember { ArcPreferencesStore(context) }
    val repository = remember { CloudSession.repositoryFor(context, prefs.effectiveTelegramApiId(), prefs.effectiveTelegramApiHash()) }
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var scanTick by remember { mutableIntStateOf(0) }
    var snapshot by remember { mutableStateOf(MediaLibrarySnapshot()) }
    var canRead by remember { mutableStateOf(hasVideoReadPermission(context)) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showLogin by rememberSaveable { mutableStateOf(!prefs.telegramWelcomeSeen) }
    var page by rememberSaveable { mutableStateOf(TvPage.HOME) }
    var titleKey by rememberSaveable { mutableStateOf<String?>(null) }
    var playback by remember { mutableStateOf<ActiveVideoPlayback?>(null) }
    LaunchedEffect(playback != null, mode) { onPlaybackActive(playback != null) }
    SideEffect {
        if (!television && playback == null) {
            context.findActivity()?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    val auth by repository.authState.collectAsState()
    val demo by repository.demoMode.collectAsState()
    val demoPending by repository.demoPending.collectAsState()
    val repositoryBusy by repository.busy.collectAsState()
    val downloads by repository.downloads.collectAsState()
    val keepLine by repository.keepLine.collectAsState()
    LaunchedEffect(demo) { if (demo) DemoCatalog.seedInto(prefs) }
    val shelfHandle = rememberCollectionShelf(repository, prefs, snapshot)
    val shelf by shelfHandle.shelf
    val savedState = rememberSaveableStateHolder()
    val releases = remember { mutableMapOf<Int, Job>() }
    var lastCloud by remember { mutableStateOf<CloudVideoItem?>(null) }

    fun releaseLater(file: CloudVideoItem) {
        releases[file.fileId]?.cancel()
        releases[file.fileId] = scope.launch {
            repository.breakOffFetch(file)
            delay(1_500)
            repository.forgetCopy(file)
            releases.remove(file.fileId)
        }
    }
    fun hold(file: Playable?) {
        val incoming = file as? CloudVideoItem
        lastCloud?.takeIf { it.fileId != incoming?.fileId }?.let(::releaseLater)
        incoming?.let { releases.remove(it.fileId)?.cancel() }
        lastCloud = incoming
    }
    fun play(file: Playable, files: List<Playable>, slots: List<List<Long>> = emptyList(), card: MediaCard? = null) {
        hold(file)
        prefs.rememberWatchedAt(file.stableId)
        if (slots.isNotEmpty()) {
            val resume = PlayOrder.positionByCopy(slots, prefs.resumePositions)[file.stableId] ?: 0L
            prefs.rememberResumePosition(file.stableId, resume)
        }
        playback = ActiveVideoPlayback(file.toPlayerRow(), files.map { it.toPlayerRow() }, "tv_${file.stableId}",
            files.filterIsInstance<CloudVideoItem>(), slots, card)
    }
    fun playTitle(title: ShelfTitle) {
        val choice = title.nextPlayChoice(prefs.resumePositions, prefs.watchedAt, shelf.savedIds)
        val file = title.parts.firstOrNull { it.stableId == choice?.partId } ?: title.representative
        val (queue, slots) = title.playbackQueueFor(file)
        play(file, queue, slots, title.card)
    }
    fun perform(action: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            notice = null
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { notice = "Couldn't finish that request. Check your connection and try again." }
            finally { busy = false }
        }
    }
    fun refresh() {
        scanTick++
        if (auth.stage == CloudAuthStage.AUTHORIZED) perform {
            when (val result = repository.readShelf(prefs.movieFolderChatId)) {
                is CloudRepository.ShelfRead.Ready -> prefs.rememberMovieFolder(result.chatId)
                CloudRepository.ShelfRead.Gone -> notice = "No collection found. Add your videos from Settings."
            }
        }
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        canRead = hasVideoReadPermission(context)
        scanTick++
        if (!canRead) notice = "Video access wasn't granted. You can still use your Telegram library."
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val name = runCatching {
                context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull() ?: "Local video"
            val file = VideoItem(id = uri.toString().hashCode().toLong().and(0x7fffffffL) + Long.MAX_VALUE / 2,
                uri = uri, title = name, bucketId = "document", folderName = if (television) "On this TV" else "Opened file", durationMs = 0L,
                durationFormatted = "", sizeBytes = 0L, dateAddedSec = 0L)
            play(file, listOf(file))
        }
    }
    fun keepOffline(file: CloudVideoItem) {
        if (DownloadNotifier.needsPermissionAsk(context)) {
            notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        scope.launch { repository.download(file) }
    }
    LaunchedEffect(repository) { repository.begin() }
    LaunchedEffect(repository, prefs.movieFolderChatId) { repository.restoreManifest(prefs.movieFolderChatId) }
    LaunchedEffect(auth.stage) {
        if (auth.stage == CloudAuthStage.AUTHORIZED) { showLogin = false; prefs.rememberTelegramWelcome() }
    }
    LaunchedEffect(scanTick, canRead) {
        if (canRead) {
            try { snapshot = scanDeviceVideos(context) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { notice = if (television) "Couldn't read videos on this TV. Try granting video access again."
                else "Couldn't read device videos. Try granting video access again." }
        } else snapshot = MediaLibrarySnapshot()
    }
    LaunchedEffect(playback) { if (playback == null) hold(null) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) { canRead = hasVideoReadPermission(context); scanTick++ }
        }
        owner.lifecycle.addObserver(observer)
        val window = context.findActivity()?.window
        if (television) window?.let { WindowCompat.getInsetsController(it, it.decorView).hide(WindowInsetsCompat.Type.systemBars()) }
        onDispose {
            owner.lifecycle.removeObserver(observer)
            window?.let { WindowCompat.getInsetsController(it, it.decorView).show(WindowInsetsCompat.Type.systemBars()) }
        }
    }
    DisposableEffect(showLogin) {
        val window = context.findActivity()?.window
        if (showLogin) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { if (showLogin) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    LaunchedEffect(notice) { if (notice != null) { delay(7_000); notice = null } }
    BackHandler(playback == null && (titleKey != null || showLogin || page != TvPage.HOME)) {
        when {
            showLogin -> { showLogin = false; prefs.rememberTelegramWelcome() }
            titleKey != null -> titleKey = null
            else -> page = TvPage.HOME
        }
    }

    SharedTransitionLayout {
        val sharedScope = this
        AnimatedContent(targetState = playback, contentKey = { it?.video?.id ?: "browse" },
            transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "TV playback") { current ->
            if (current != null) {
                BackHandler { playback = null }
                HeroVideoPlayerScreen(
                    playback = current, prefsStore = prefs, sharedTransitionScope = sharedScope,
                    animatedVisibilityScope = this,
                    cloudRepository = repository.takeIf { current.cloudSources.isNotEmpty() },
                    onSelectAdjacentVideo = { next ->
                        hold(current.cloudSources.firstOrNull { it.stableId == next.id } ?: next)
                        prefs.rememberWatchedAt(next.id)
                        playback = current.copy(video = next, switchReason = null, refusedCopies = emptySet())
                    },
                    onFallToAnotherCopy = { next, reason ->
                        hold(current.cloudSources.firstOrNull { it.stableId == next.id } ?: next)
                        prefs.rememberWatchedAt(next.id)
                        playback = current.copy(video = next, switchReason = reason, refusedCopies = current.refusedCopies + current.video.id)
                    }, onDismiss = { playback = null }, tvMode = television,
                    restoreOrientation = if (television) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                )
            } else {
                Box(Modifier.fillMaxSize().background(TvColors.Background)) {
                    val selected = shelf.resolved.firstOrNull { it.group.key == titleKey }
                    when {
                        showLogin -> if (television) {
                            TvTelegramLogin(repository) { showLogin = false; prefs.rememberTelegramWelcome() }
                        } else {
                            val insets = WindowInsets.systemBars.asPaddingValues()
                            Box(Modifier.fillMaxSize().background(TvColors.Background)) {
                                TelegramOnboarding(
                                    state = auth,
                                    busy = repositoryBusy,
                                    started = true,
                                    hasCollection = prefs.movieFolderChatId != 0L,
                                    setupBusy = busy,
                                    setupError = notice,
                                    demoPending = demoPending,
                                    topPadding = insets.calculateTopPadding(),
                                    bottomPadding = insets.calculateBottomPadding(),
                                    onStart = {
                                        if (auth.stage == CloudAuthStage.FAILED ||
                                            (auth.stage == CloudAuthStage.READY_TO_START && auth.error != null)) {
                                            repository.retryAuthorization()
                                        } else repository.begin()
                                    },
                                    onWelcome = { showLogin = false; prefs.rememberTelegramWelcome() },
                                    onExit = { showLogin = false; prefs.rememberTelegramWelcome() },
                                    onPhone = repository::submitPhoneNumber,
                                    onCode = repository::submitCode,
                                    onPassword = repository::submitPassword,
                                    onRegistration = repository::submitRegistration,
                                    onKeys = prefs::updateTelegramCredentials,
                                    onChangeNumber = repository::resetToPhoneNumber,
                                    onSetup = {
                                        if (prefs.movieFolderChatId != 0L) {
                                            showLogin = false
                                        } else perform {
                                            prefs.rememberMovieFolder(repository.ensureShelf(0L))
                                            showLogin = false
                                        }
                                    },
                                )
                            }
                        }
                        selected != null -> savedState.SaveableStateProvider("title_${selected.group.key}") {
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                TvTitleDetails(selected, prefs, shelf.authorized,
                                    twoPane = !television && maxWidth >= 900.dp,
                                    touchMode = !television,
                                    siblings = shelf.resolved,
                                    onSelectTitle = { titleKey = it.group.key },
                                    downloads = downloads,
                                    onDownload = ::keepOffline,
                                    onCancelDownload = { scope.launch { repository.cancelDownload(it) } },
                                    onRemoveDownload = { scope.launch { repository.removeDownload(it) } },
                                    onPlay = {
                                        val (queue, slots) = selected.playbackQueueFor(it)
                                        play(it, queue, slots, selected.card)
                                    },
                                    onBack = { titleKey = null },
                                    onNavigate = { titleKey = null; page = it })
                            }
                        }
                        else -> savedState.SaveableStateProvider("browse") {
                            TvBrowseShell(page, { page = it }, shelf, prefs, snapshot,
                                canRead, busy || shelfHandle.refreshing, onTitle = { titleKey = it.group.key }, onPlayTitle = ::playTitle,
                                mode = mode,
                                downloads = downloads,
                                keepLine = keepLine,
                                progress = repository.progress,
                                onCancelDownload = { scope.launch { repository.cancelDownload(it) } },
                                onRemoveDownload = { scope.launch { repository.removeDownload(it) } },
                                onLocal = { play(it, snapshot.videos.ifEmpty { listOf(it) }) },
                                onResume = { item ->
                                    val title = item.title
                                    if (title != null) playTitle(title)
                                    else item.local?.let { play(it, snapshot.videos) }
                                },
                                onSignIn = { showLogin = true }, onRefresh = ::refresh,
                                onPermission = { permissions.launch(requiredVideoPermissions()) },
                                onOpenFile = {
                                    runCatching { openFile.launch(arrayOf("video/*")) }.onFailure {
                                        notice = if (television) "This TV has no file picker. Grant video access to browse indexed videos instead."
                                            else "No file picker is available. Grant video access to browse indexed videos instead."
                                    }
                                },
                                onCreateShelf = { perform {
                                    val id = repository.ensureShelf(prefs.movieFolderChatId)
                                    prefs.rememberMovieFolder(id)
                                    notice = "Forward your videos to Arc Player Server in Telegram, then refresh this library."
                                } },
                                demoMode = demo,
                                onExitDemo = {
                                    if (prefs.movieFolderChatId == DemoCatalog.CHAT_ID) prefs.rememberMovieFolder(0L)
                                    repository.exitDemo()
                                },
                            )
                        }
                    }
                    notice?.let {
                        TvReveal(Modifier.align(Alignment.BottomCenter).padding(32.dp)) {
                            Text(it, color = TvColors.Text, fontSize = 16.sp,
                                modifier = Modifier.tvGlass(CircleShape, .78f).padding(horizontal = 24.dp, vertical = 14.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvBrowseShell(
    page: TvPage, onPage: (TvPage) -> Unit, shelf: CollectionShelf, prefs: ArcPreferencesStore,
    snapshot: MediaLibrarySnapshot,
    canRead: Boolean, busy: Boolean, onTitle: (ShelfTitle) -> Unit, onPlayTitle: (ShelfTitle) -> Unit, onLocal: (VideoItem) -> Unit,
    onResume: (CollectionResume) -> Unit, onSignIn: () -> Unit, onRefresh: () -> Unit,
    onPermission: () -> Unit, onOpenFile: () -> Unit, onCreateShelf: () -> Unit,
    demoMode: Boolean = false, onExitDemo: () -> Unit = {},
    mode: TvShellMode = TvShellMode.TELEVISION,
    downloads: Map<Long, DownloadEntry> = emptyMap(),
    keepLine: List<Long> = emptyList(),
    progress: StateFlow<Map<Int, CloudProgress>>,
    onCancelDownload: (CloudVideoItem) -> Unit,
    onRemoveDownload: (CloudVideoItem) -> Unit,
) {
    val touch = mode == TvShellMode.EXPANDED_TOUCH
    var showDownloads by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = touch && showDownloads) { showDownloads = false }
    val initialFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (!touch) initialFocus.requestFocus() }
    Row(Modifier.fillMaxSize()) {
        TvRail(page, { showDownloads = false; onPage(it) }, shelf.authorized, Modifier.padding(start = 12.dp), initialFocus, mode)
        Box(Modifier.weight(1f).fillMaxHeight()) {
            // The reference home sits on a dimmed wash of its own featured artwork; the glass
            // chips and cards need something behind them to read against.
            if (page == TvPage.HOME) {
                val hero = shelf.featured.firstOrNull() ?: shelf.titles.firstOrNull()
                val art = hero?.let { shelfArtUrl(it, prefs.titleDetail(it.providerId, it.isSeries, it.providerSource)) }
                if (art != null) {
                    TvArtwork(art, null, Modifier.fillMaxSize().graphicsLayer { alpha = .22f }, 1280)
                    Box(Modifier.fillMaxSize().background(
                        Brush.verticalGradient(listOf(TvColors.Background.copy(alpha = .5f), TvColors.Background.copy(alpha = .82f), TvColors.Background))))
                }
            }
            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    val (enter, exit) = jellyTabCrossSlide(targetState.ordinal > initialState.ordinal)
                    enter togetherWith exit
                },
                label = "tv_page",
            ) { current ->
                when (current) {
                    TvPage.HOME -> TvHome(shelf, prefs, busy, onTitle, onPlayTitle, onResume, onSignIn, onRefresh, { onPage(TvPage.SETTINGS) })
                    TvPage.SEARCH, TvPage.LIBRARY -> TvLibrary(current == TvPage.SEARCH, shelf, prefs, onTitle, onSignIn)
                    TvPage.SETTINGS -> if (touch && showDownloads) {
                        TvDownloads(shelf, downloads, keepLine, progress, prefs, { showDownloads = false },
                            { showDownloads = false; onTitle(it) }, onCancelDownload, onRemoveDownload)
                    } else TvSettings(shelf, prefs, snapshot, canRead, busy, onSignIn, onRefresh,
                        onPermission, onOpenFile, onCreateShelf, onLocal, demoMode, onExitDemo, touch,
                        onDownloads = { showDownloads = true })
                }
            }
        }
    }
}

@Composable
private fun TvDownloads(
    shelf: CollectionShelf,
    downloads: Map<Long, DownloadEntry>,
    keepLine: List<Long>,
    progress: StateFlow<Map<Int, CloudProgress>>,
    prefs: ArcPreferencesStore,
    onBack: () -> Unit,
    onOpenTitle: (ShelfTitle) -> Unit,
    onCancelDownload: (CloudVideoItem) -> Unit,
    onRemoveDownload: (CloudVideoItem) -> Unit,
) {
    DownloadsContent(
        shelf = shelf,
        downloads = downloads,
        keepLine = keepLine,
        progress = progress,
        prefsStore = prefs,
        gridState = rememberLazyGridState(),
        header = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvAction("Back", onBack)
                Text("Downloads", color = TvColors.Text, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            }
        },
        topPadding = 24.dp,
        bottomPadding = 32.dp,
        onOpenTitle = onOpenTitle,
        onCancelDownload = onCancelDownload,
        onRemoveDownload = onRemoveDownload,
    )
}

private fun shelfMatchesFilter(title: ShelfTitle, filter: String, prefs: ArcPreferencesStore): Boolean = when (filter) {
    "Movies" -> !title.isSeries
    "Series" -> title.isSeries
    "Favourites" -> title.parts.any { it.stableId in prefs.favoriteIds }
    else -> true
}

@Composable
private fun TvHome(shelf: CollectionShelf, prefs: ArcPreferencesStore, busy: Boolean, onTitle: (ShelfTitle) -> Unit,
    onPlayTitle: (ShelfTitle) -> Unit, onResume: (CollectionResume) -> Unit, onSignIn: () -> Unit, onRefresh: () -> Unit, onSettings: () -> Unit) {
    var filter by rememberSaveable { mutableStateOf("All") }
    val featured = (shelf.featured.ifEmpty { shelf.titles }).filter { shelfMatchesFilter(it, filter, prefs) }
    val movies = shelf.movies.filter { shelfMatchesFilter(it, filter, prefs) }
    val series = shelf.series.filter { shelfMatchesFilter(it, filter, prefs) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 32.dp, top = 24.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        item("header") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Home", color = TvColors.Text, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Text(if (shelf.authorized) "Telegram connected" else "Local library", fontSize = 13.sp, color = TvColors.Muted)
                TvAction(if (busy) "Refreshing…" else "Refresh", onRefresh, enabled = !busy)
            }
        }
        item("chips") {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf("All", "Movies", "Series", "Favourites").forEach { label ->
                    TvChip(label, filter == label, { filter = label })
                }
            }
        }
        if (shelf.readFailed) item { TvEmpty("Your connection needs a moment", "Saved titles are still available. Refresh to reconnect to Telegram.") }
        if (featured.isNotEmpty()) item("featured") {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Featured", color = TvColors.Text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    items(featured.take(10), key = { it.group.key }) { title ->
                        StaggeredListItem(index = featured.indexOf(title), arrivalKey = "tv_feat_${title.group.key}") {
                            TvFeaturedCard(title, prefs) { onTitle(title) }
                        }
                    }
                }
            }
        }
        if (shelf.continuing.isNotEmpty()) item("continue") {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Continue watching", color = TvColors.Text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    items(shelf.continuing, key = { it.key }) { item ->
                        StaggeredListItem(index = shelf.continuing.indexOf(item), arrivalKey = "tv_cont_${item.key}") {
                            val title = item.title ?: item.keptOf
                            TvPoster(item.name, title?.let { shelfArtUrl(it, prefs.titleDetail(it.providerId, it.isSeries, it.providerSource)) },
                                Modifier.width(232.dp), true, { onResume(item) }) {
                                val ratio = if (item.progress.lengthMs > 0) item.progress.resumeMs.toFloat() / item.progress.lengthMs else 0f
                                LinearProgressIndicator(progress = { ratio.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(3.dp), color = TvColors.Accent, trackColor = Color.White.copy(alpha = .15f))
                            }
                        }
                    }
                }
            }
        }
        if (shelf.loading && shelf.titles.isEmpty()) item { TvShelfSkeleton() }
        if (movies.isNotEmpty()) item("movies") { TvTitleRow("Movies for tonight", movies, onTitle) }
        if (series.isNotEmpty()) item("series") { TvTitleRow("One more episode", series, onTitle) }
        if (shelf.titles.isEmpty() && !shelf.loading) item {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                TvEmpty("Make yourself at home", if (shelf.authorized) "Your existing Arc Player Server collection will appear here. Add videos from Settings, then refresh."
                    else "Scan the Telegram QR code to bring your collection to this screen, or use Settings to browse local videos.")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!shelf.authorized) TvAction("Connect Telegram", onSignIn)
                    else TvAction("Add videos", onSettings)
                }
            }
        }
    }
}

@Composable
private fun TvFeaturedCard(title: ShelfTitle, prefs: ArcPreferencesStore, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val presses = remember { MutableInteractionSource() }
    val pressed by presses.collectIsPressedAsState()
    val active = focused || pressed
    Box(
        Modifier.width(320.dp).aspectRatio(16f / 9f)
            .onFocusChanged { focused = it.isFocused }
            .tvJellyFocus(active, 1.03f)
            .border(2.dp, if (active) TvColors.Focus else Color.Transparent, TvCardShape)
            .clip(TvCardShape)
            .clickable(interactionSource = presses, indication = null, onClick = onClick),
    ) {
        TvArtwork(shelfArtUrl(title, prefs.titleDetail(title.providerId, title.isSeries, title.providerSource)), title.name, Modifier.fillMaxSize(), 600)
        Box(Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .78f)))))
        Row(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(title.name, color = TvColors.Text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(listOfNotNull(title.group.year?.toString(), if (title.isSeries) "Series" else "Movie").joinToString(" · "),
                color = TvColors.Muted, fontSize = 13.sp, maxLines = 1)
        }
        if (focused) {
            Box(Modifier.align(Alignment.TopEnd).padding(10.dp).size(34.dp)
                .background(TvColors.Focus, CircleShape), contentAlignment = Alignment.Center) {
                androidx.compose.material3.Icon(com.aeswox.arcplayer.ui.components.HugeIcons.Play, null,
                    tint = Color.Black, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun TvTitleRow(label: String, titles: List<ShelfTitle>, onTitle: (ShelfTitle) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(label, color = TvColors.Text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items(titles, key = { it.group.key }) { title ->
                StaggeredListItem(index = titles.indexOf(title), arrivalKey = "tv_row_${title.group.key}") {
                    TvPoster(title.name, title.posterUrl, Modifier.width(142.dp), false, { onTitle(title) })
                }
            }
        }
    }
}

@Composable
internal fun TvPoster(name: String, url: String?, modifier: Modifier, wide: Boolean, onClick: () -> Unit, extra: @Composable () -> Unit = {}) {
    var focused by remember { mutableStateOf(false) }
    val presses = remember { MutableInteractionSource() }
    val pressed by presses.collectIsPressedAsState()
    val active = focused || pressed
    Column(modifier.onFocusChanged { focused = it.isFocused }
        .tvJellyFocus(active, 1.04f)
        .border(2.dp, if (active) TvColors.Focus else Color.Transparent, TvCardShape)
        .clip(TvCardShape).background(if (active) Color.White.copy(alpha = .08f) else Color.Transparent)
        .clickable(interactionSource = presses, indication = null, onClick = onClick)
        .padding(4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 9f else 2f / 3f).clip(RoundedCornerShape(12.dp))) {
            TvArtwork(url, name, Modifier.fillMaxSize(), if (wide) 600 else 360)
            if (url == null) Text(name, color = TvColors.Muted, fontSize = 18.sp, maxLines = 4,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.align(Alignment.Center).padding(16.dp))
        }
        extra()
        Text(name, color = TvColors.Text, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.heightIn(min = 40.dp).padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

@Composable
private fun TvLibrary(search: Boolean, shelf: CollectionShelf, prefs: ArcPreferencesStore, onTitle: (ShelfTitle) -> Unit, onSignIn: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("All") }
    val titles = shelf.titles.filter { title ->
        (!search || title.name.contains(query.trim(), ignoreCase = true)) && shelfMatchesFilter(title, filter, prefs)
    }
    Column(Modifier.fillMaxSize().padding(start = 20.dp, end = 32.dp, top = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(if (search) "Find your next watch" else "Your library", color = TvColors.Text, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        if (search) OutlinedTextField(query, { query = it }, label = { Text("Search your collection") }, singleLine = true,
            shape = CircleShape,
            modifier = Modifier.fillMaxWidth().tvGlass(CircleShape, .5f),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = TvColors.Text, unfocusedTextColor = TvColors.Text,
                focusedBorderColor = Color.Transparent, unfocusedBorderColor = Color.Transparent,
                focusedLabelColor = TvColors.Muted, unfocusedLabelColor = TvColors.Muted,
                cursorColor = TvColors.Focus))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf("All", "Movies", "Series", "Favourites").forEach { label ->
                TvChip(label, filter == label, { filter = label })
            }
        }
        if (shelf.loading && titles.isEmpty()) TvShelfSkeleton()
        else if (titles.isEmpty()) {
            TvEmpty(if (search && query.isNotBlank()) "No matching titles" else "Nothing here yet",
                if (search && query.isNotBlank()) "Try another title or switch the filter." else "Your saved films and series will appear here.")
            if (!shelf.authorized) TvAction("Connect Telegram", onSignIn)
        } else LazyVerticalGrid(columns = GridCells.Adaptive(138.dp), contentPadding = PaddingValues(4.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            items(titles, key = { it.group.key }) { title ->
                StaggeredListItem(index = titles.indexOf(title), arrivalKey = "tv_lib_${title.group.key}") {
                    TvPoster(title.name, title.posterUrl, Modifier.fillMaxWidth(), false, { onTitle(title) })
                }
            }
        }
    }
}

@Composable
private fun TvSettings(shelf: CollectionShelf, prefs: ArcPreferencesStore, snapshot: MediaLibrarySnapshot,
    canRead: Boolean, busy: Boolean, onSignIn: () -> Unit, onRefresh: () -> Unit, onPermission: () -> Unit,
    onOpenFile: () -> Unit, onCreateShelf: () -> Unit, onLocal: (VideoItem) -> Unit,
    demoMode: Boolean = false, onExitDemo: () -> Unit = {}, touch: Boolean = false,
    onDownloads: () -> Unit = {}) {
    var confirmCreate by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var tvServer by remember { mutableStateOf(TvServerConfigStore.load(context)) }
    val tvServerState by TvServerService.state.collectAsState()
    LaunchedEffect(tvServerState) {
        tvServer = TvServerConfigStore.load(context)
    }
    val pairings by TvPairing.pending.collectAsState()
    LaunchedEffect(pairings.isEmpty()) {
        while (pairings.isNotEmpty()) {
            delay(1_000)
            TvPairing.sweep()
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 32.dp, top = 24.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        item { Text("Settings", color = TvColors.Text, fontSize = 30.sp, fontWeight = FontWeight.Bold) }
        item {
            Column(Modifier.fillMaxWidth().tvGlass(TvCardShape, .6f).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TvEmpty("Your Telegram collection", when {
                    demoMode -> "Reviewer demo library is active. Exit demo mode to connect your own Telegram account."
                    shelf.authorized -> "Connected. Forward videos to Arc Player Server from Telegram on your phone. " +
                        if (touch) "Watch progress is stored on this device." else "Your TV reads the same collection. Watch progress is stored on this device."
                    else -> "Connect with a QR code, or use your phone number. You can browse local videos without an account."
                })
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (demoMode) TvAction("Exit demo mode", onExitDemo)
                    else if (!shelf.authorized) TvAction("Connect Telegram", onSignIn)
                    else TvAction("Add from Telegram", { confirmCreate = true }, enabled = !busy)
                    TvAction(if (busy) "Refreshing…" else "Refresh library", onRefresh, enabled = !busy)
                }
            }
        }
        item {
            Column(Modifier.fillMaxWidth().tvGlass(TvCardShape, .6f).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TvEmpty(if (touch) "On this device" else "On this TV", if (canRead) "Videos in the device's media library are listed below. Open a file to use an attached drive."
                    else "Allow video access to include local films, or choose a file from an attached drive.")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvAction(if (canRead) "Video access" else "Allow video access", onPermission)
                    TvAction("Open a video", onOpenFile)
                }
            }
        }
        items(snapshot.videos, key = { it.id }) { file ->
            TvAction(file.title, { onLocal(file) }, Modifier.fillMaxWidth())
        }
        if (touch) item("downloads") {
            Column(Modifier.fillMaxWidth().tvGlass(TvCardShape, .6f).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TvEmpty("Downloads", "Manage films kept on this device for offline viewing.")
                TvAction("Open downloads", onDownloads, Modifier.fillMaxWidth())
            }
        }
        if (touch) item("tv-server") {
            Column(Modifier.fillMaxWidth().tvGlass(TvCardShape, .6f).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TvEmpty("TV access", "Let a TV on the same Wi-Fi browse and play this library.")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("Serve films to a TV", color = TvColors.Text, modifier = Modifier.weight(1f))
                    Switch(
                        checked = tvServer.enabled,
                        onCheckedChange = { enabled ->
                            tvServer = tvServer.copy(enabled = enabled)
                            TvServerConfigStore.save(context, tvServer)
                            if (enabled) TvServerService.start(context) else TvServerService.stop(context)
                        },
                        modifier = Modifier.semantics { contentDescription = "Serve films to a TV" },
                    )
                }
                val failedState = tvServerState as? TvServerState.Failed
                if (!tvServer.enabled && failedState != null) {
                    Text(failedState.reason, color = Color(0xFFFF6B6B), fontSize = 12.sp)
                }
                if (tvServer.enabled) {
                    val host = rememberLiveLanHost(context, active = tvServer.enabled)
                    Text(host?.let { "http://$it:${tvServer.port}" } ?: "No LAN address available",
                        color = TvColors.Muted, fontSize = 13.sp)
                    Text(
                        when (val state = tvServerState) {
                            is TvServerState.Running -> if (state.activeStreams > 0) "Streaming to TV" else "Waiting for TV · turns off automatically after 15 min idle"
                            is TvServerState.Failed -> state.reason
                            TvServerState.Stopped -> "Starting TV server…"
                        },
                        color = if (tvServerState is TvServerState.Failed) Color(0xFFFF6B6B) else TvColors.Muted,
                        fontSize = 12.sp,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(tvServer.token, color = TvColors.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        TvAction("New key", {
                            tvServer = tvServer.copy(token = TvServerConfigStore.rotateToken(context))
                            TvServerService.restart(context)
                        })
                    }
                    pairings.forEach { pairing ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("${pairing.tvName} · Code ${pairing.code}", color = TvColors.Text,
                                modifier = Modifier.weight(1f))
                            TvAction("Deny", onClick = { TvPairing.answer(pairing.code, approved = false) })
                            TvAction("Allow", onClick = { TvPairing.answer(pairing.code, approved = true) })
                        }
                    }
                }
            }
        }
        item {
            Column(Modifier.fillMaxWidth().tvGlass(TvCardShape, .6f).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TvEmpty("Playback engine", "The decoder behind playback. Applies from the next film that opens; the film on screen keeps the engine it started on.")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    PlayerEngineKind.entries.forEach { kind ->
                        val inUse = prefs.playerEngine == kind
                        TvAction(
                            if (inUse) "${kind.label} · in use" else kind.label,
                            { prefs.updatePlayerEngine(kind) },
                            enabled = !inUse,
                        )
                    }
                }
            }
        }
        item {
            Column(Modifier.fillMaxWidth().tvGlass(TvCardShape, .6f).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TvEmpty("Subtitles", "Audio, subtitle tracks and timing are available from the player. Selecting subtitles can use software decoding, which may be slower for demanding video.")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    TvAction("Smaller", { prefs.updateSubtitleStyle(prefs.subtitleLiftPercent, prefs.subtitleSizePercent - 10) })
                    Text("${prefs.subtitleSizePercent}%", color = TvColors.Text, fontSize = 18.sp)
                    TvAction("Larger", { prefs.updateSubtitleStyle(prefs.subtitleLiftPercent, prefs.subtitleSizePercent + 10) })
                }
            }
        }
        item { TvEmpty("Arc Player ${BuildConfig.VERSION_NAME}", if (touch)
            "Touch, keyboard and controller friendly. Playback powered by VideoLAN LibVLC and Media3 (ExoPlayer), selectable in Settings; Telegram connectivity powered by TDLib."
            else "Built for your remote. Use the directional buttons to browse, OK to select, and Back to return. Playback powered by VideoLAN LibVLC and Media3 (ExoPlayer), selectable in Settings; Telegram connectivity powered by TDLib.") }
        item { TvEmpty("Data sources", "This product uses the TMDB API but is not endorsed or certified by TMDB. Fallback metadata and artwork provided by TheTVDB.com (tvdb). Additional metadata comes from AniList, IMDb and Wikipedia. Artwork belongs to its respective owners.") }
    }
    if (confirmCreate) FrostedDialog(
        onDismissRequest = { confirmCreate = false },
        title = { Text("Add your videos") },
        text = { Text("Arc will reuse your existing Arc Player Server channel, or create a private one if none exists. Forward your videos to that channel from Telegram, then refresh this library.") },
        confirmButton = { TvAction("Continue", { confirmCreate = false; onCreateShelf() }) },
        dismissButton = { TvAction("Cancel", { confirmCreate = false }) },
    )
}

@Composable
private fun TvEmpty(title: String, body: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, color = TvColors.Text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Text(body, color = TvColors.Muted, fontSize = 16.sp, lineHeight = 24.sp)
    }
}

@Composable
private fun TvShelfSkeleton() {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        repeat(4) { Box(Modifier.width(142.dp).height(210.dp).clip(TvCardShape)) { JellySkeleton() } }
    }
}
