package tato

import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider

val Base = Color(0xFF10151F)
val Layer = Color(0xFF1C2636)
val LayerRaised = Color(0xFF26364C)
val Aqua = Color(0xFF70D6E5)
val Ink = Color(0xFFF4F7FB)
val Hint = Color(0xFFADBDCF)
val Night = darkColorScheme(
    primary = Aqua, onPrimary = Base, primaryContainer = Color(0xFF174954),
    onPrimaryContainer = Color(0xFFC6F8FF), background = Base, onBackground = Ink,
    surface = Base, onSurface = Ink, surfaceVariant = Layer, onSurfaceVariant = Hint,
    secondaryContainer = LayerRaised, onSecondaryContainer = Aqua, surfaceContainer = Layer,
    surfaceContainerHigh = Layer, outline = Color(0xFF6B7F9A)
)

class MainActivity : ComponentActivity() {
    private val zoneReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = model.updateZone()
    }

    override fun onResume() {
        super.onResume()
        registerReceiver(zoneReceiver, IntentFilter(Intent.ACTION_TIMEZONE_CHANGED))
        model.updateZone()
    }

    override fun onPause() {
        unregisterReceiver(zoneReceiver)
        super.onPause()
    }

    private val model by viewModels<LibraryViewModel> {
        ViewModelProvider.AndroidViewModelFactory(application)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        if (savedInstanceState == null && intent.action != Intent.ACTION_MAIN) model.share(intent)
        setContent {
            MaterialTheme(colorScheme = Night) {
                // Text outside a Material Surface (player overlays, card badges) inherits this
                // instead of the platform default, which is black.
                CompositionLocalProvider(LocalContentColor provides Ink) { RecordRoot(model) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) model.share(intent)
    }

    override fun onStop() {
        super.onStop()
        model.app.enqueueSync()
    }
}

enum class Section(val label: String, val icon: ImageVector) {
    WALL("视频库", Icons.Outlined.Dashboard),
    CHATS("对话", Icons.Outlined.Forum),
    SAVED("收藏", Icons.Outlined.BookmarkBorder),
    SETTINGS("我的", Icons.Outlined.PersonOutline)
}

@Composable
fun Tool(icon: ImageVector, title: String, tint: Color = Ink, onClick: () -> Unit) {
    IconButton(onClick) { Icon(icon, title, tint = tint, modifier = Modifier.size(23.dp)) }
}

@Composable
fun Heading(label: String, modifier: Modifier = Modifier) {
    Text(label, modifier, color = MaterialTheme.colorScheme.onBackground,
        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
}

@Composable
fun RecordRoot(vm: LibraryViewModel) {
    val source = androidx.lifecycle.viewmodel.compose.viewModel<TatoSourceViewModel>()
    LaunchedEffect(vm.loaded) {
        if (vm.loaded && vm.library.setting("tatoSource") == "1") source.loadDialogs(vm, automatic = true)
    }
    LaunchedEffect(vm.query.dateRange(), vm.query.dialogs) {
        source.prioritize(vm, vm.query)
    }
    var section by rememberSaveable { mutableStateOf(Section.WALL) }
    var sheet by rememberSaveable { mutableStateOf("") }
    var addFlow by rememberSaveable { mutableStateOf(false) }
    val snack = remember { SnackbarHostState() }
    var previous by remember { mutableStateOf(Browse()) }
    val play = vm.playback
    // Keep every column's scroll offset while another tab replaces the wall.
    // Only a new query or an explicit position reset creates a new grid.
    val grid = key(vm.refreshId) {
        val initialIndex = remember {
            vm.anchor?.let { marker -> vm.cards.indexOfFirst { it.video.rowId == marker.id } } ?: 0
        }
        rememberLazyStaggeredGridState(initialFirstVisibleItemIndex = initialIndex.coerceAtLeast(0))
    }
    LaunchedEffect(Unit) {
        vm.messages.collect { message ->
            snack.currentSnackbarData?.dismiss()
            val result = snack.showSnackbar(message.text, if (message.undo == null) null else "撤销",
                duration = SnackbarDuration.Short)
            if (result == SnackbarResult.ActionPerformed) message.undo?.invoke()
        }
    }

    fun goWall(query: Browse) {
        vm.reload(query, true, restore = true)
        section = Section.WALL
    }

    fun openAdd() {
        if (vm.tatoAuthorized) sheet = "tato-source"
        else {
            addFlow = true
            sheet = "tato-login"
        }
    }

    BackHandler(section != Section.WALL && play == null) {
        if (section == Section.SAVED) vm.reload(previous, true, restore = true)
        section = Section.WALL
    }
    Box(Modifier.fillMaxSize().background(Base)) {
        Scaffold(
            containerColor = Base,
            contentColor = Ink,
            bottomBar = {
                NavigationBar(containerColor = Base, contentColor = Ink, tonalElevation = 0.dp) {
                    Section.entries.forEach { item ->
                        NavigationBarItem(
                            selected = item == section,
                            icon = { Icon(item.icon, null) }, label = { Text(item.label) },
                            colors = NavigationBarItemDefaults.colors(selectedTextColor = Aqua, indicatorColor = Layer),
                            onClick = {
                                if (item == section) return@NavigationBarItem
                                if (item == Section.SAVED) {
                                    if (section == Section.WALL) vm.rememberPosition(grid.firstVisibleItemIndex)
                                    previous = vm.query
                                    vm.reload(Browse(Filter.FAVORITE), true)
                                } else if (section == Section.SAVED) {
                                    vm.reload(previous, true, restore = true)
                                }
                                section = item
                            }
                        )
                    }
                }
            }
        ) { insets ->
            Box(Modifier.fillMaxSize().padding(insets)) {
                when (section) {
                    Section.WALL, Section.SAVED -> Wall(vm, grid, section == Section.SAVED,
                        covered = play != null || sheet.isNotEmpty() || vm.preview != null,
                        open = { target -> if (target == "add") openAdd() else sheet = target })
                    Section.CHATS -> DialogsScreen(vm, ::goWall, ::openAdd) { sheet = "dedup" }
                    Section.SETTINGS -> SettingsScreen(vm, ::goWall) { sheet = it }
                }
            }
        }

        if (play != null) PlayerScreen(vm, play)
        val noticePosition = if (play != null) Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 54.dp)
            else Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 84.dp)
        SnackbarHost(snack, noticePosition)
    }
    when (sheet) {
        "source" -> SourceSheet(vm, { sheet = "tato-login" }, { sheet = "tato-source" }) { sheet = "" }
        "tato-login" -> TatoLoginSheet(vm, { sheet = "tato-source" },
            { addFlow = false; sheet = "" },
            afterLogin = if (addFlow) ({ addFlow = false; sheet = "tato-source" }) else null)
        "tato-source" -> TatoSourceSheet(vm) { sheet = "" }
        "sync" -> SyncSheet(vm) { sheet = "" }
        "settings" -> PlaybackSettings(vm) { sheet = "" }
        "tato-routes" -> TatoRoutes(vm.app) { sheet = "" }
        "appearance" -> AppearanceSettings(vm) { sheet = "" }
        "tags" -> TagManager(vm, { sheet = "" }) { tag ->
            sheet = ""
            goWall(Browse(tag = tag))
        }
        "similar" -> if (play == null) SimilarSheet(vm) { sheet = "" }
        "dedup" -> DedupPanel(vm, source, { sheet = "" }) { sheet = "similar" }
    }
    if (vm.saving != null || vm.manageLists) FavoriteSheet(vm)
    vm.incoming?.let { incoming ->
        AlertDialog(
            onDismissRequest = { vm.incoming = null },
            containerColor = Layer,
            titleContentColor = Ink,
            textContentColor = Ink,
            title = { Text(incoming.title) },
            text = { Text("仅加入你选择的条目。部分应用分享的临时视频，授权到期后需重新分享。") },
            confirmButton = {
                TextButton(onClick = {
                    vm.incoming = null
                    incoming.json?.let { vm.inspect(it, "personal") } ?: vm.addItems(incoming.items)
                    section = Section.WALL
                }) { Text("加入视频库") }
            },
            dismissButton = { TextButton(onClick = { vm.incoming = null }) { Text("取消") } }
        )
    }
    vm.preview?.let { preview ->
        ImportSheet(vm, preview) { section = Section.WALL }
    }
    if (vm.busy.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = {}, containerColor = Layer, titleContentColor = Ink, textContentColor = Ink,
            title = { Text(vm.busy) }, text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = { vm.cancelTask() }) { Text("停止") } }
        )
    }
}
