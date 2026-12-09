package campus.cats

import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.annotation.DrawableRes
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal val Forest = Color(0xFF284437)

private val CampusLightColors = lightColorScheme(
    primary = Forest,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDDEADF),
    onPrimaryContainer = Forest,
    secondary = Color(0xFF984C30),
    secondaryContainer = Color(0xFFF0D5C3),
    onSecondaryContainer = Color(0xFF622B19),
    background = Color(0xFFFFF8EE),
    surface = Color(0xFFFFF8EE),
    surfaceBright = Color(0xFFFFFCF6),
    surfaceDim = Color(0xFFEADFCB),
    onBackground = Color(0xFF252D25),
    onSurface = Color(0xFF252D25),
    surfaceVariant = Color(0xFFF0E5D4),
    onSurfaceVariant = Color(0xFF625D51),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFCF6),
    surfaceContainer = Color(0xFFF8EEDE),
    surfaceContainerHigh = Color(0xFFF3E7D4),
    surfaceContainerHighest = Color(0xFFEDE0CB),
    outline = Color(0xFF887D6E),
)

private val CampusDarkColors = darkColorScheme(
    primary = Color(0xFFB2DBBD),
    onPrimary = Color(0xFF183724),
    primaryContainer = Color(0xFF2E4E3B),
    onPrimaryContainer = Color(0xFFDCFAE2),
    secondary = Color(0xFFF4B79C),
    onSecondary = Color(0xFF4F2618),
    secondaryContainer = Color(0xFF654033),
    onSecondaryContainer = Color(0xFFFFDBCC),
    background = Color(0xFF161D18),
    surface = Color(0xFF161D18),
    surfaceBright = Color(0xFF344036),
    surfaceDim = Color(0xFF111713),
    onBackground = Color(0xFFE3ECE2),
    onSurface = Color(0xFFE3ECE2),
    surfaceVariant = Color(0xFF363F37),
    onSurfaceVariant = Color(0xFFC3CEC1),
    surfaceContainerLowest = Color(0xFF0F1511),
    surfaceContainerLow = Color(0xFF202922),
    surfaceContainer = Color(0xFF28332B),
    surfaceContainerHigh = Color(0xFF313E34),
    surfaceContainerHighest = Color(0xFF3A493D),
    outline = Color(0xFFA1ACA0),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) CampusDarkColors else CampusLightColors) {
                CampusApp()
            }
        }
    }
}

internal class CampusViewModel(application: Application) : AndroidViewModel(application) {
    private val settings = application.getSharedPreferences("campus_native_settings", 0)
    val legacyOrigin: String? = application.getSharedPreferences("campuscats", 0).getString("origin", null)
    private fun configured() = sequenceOf(settings.getString("site", null), legacyOrigin, BuildConfig.CAMPUS_ORIGIN)
        .filterNotNull()
        .mapNotNull { runCatching { originUrl(it) }.getOrNull() }
        .first()
    var api by mutableStateOf(CampusApi(application, configured()))
        private set
    val drafts = Drafts(application)
    var user by mutableStateOf<JSONObject?>(null)
        private set
    var revision by mutableStateOf(0)
        private set
    var identity by mutableStateOf(0)
        private set

    fun refresh() { revision++ }

    suspend fun session() {
        val siteApi = api
        val reply = siteApi.json("/session").optJSONObject("user")
        if (api !== siteApi) return
        if (user?.optLong("id") != reply?.optLong("id")) identity++
        user = reply
    }

    suspend fun signIn(action: String, body: JSONObject): String {
        val siteApi = api
        val reply = siteApi.json("/" + action, body)
        if (api === siteApi) {
            user = reply.optJSONObject("user")
            identity++
            refresh()
        }
        return reply.text("recovery_code")
    }

    suspend fun signOut() {
        val siteApi = api
        siteApi.json("/logout", JSONObject())
        siteApi.clearSession()
        user = null
        identity++
        refresh()
    }

    suspend fun deleteAccount(password: String) {
        val siteApi = api
        siteApi.json("/account/delete", jsonOf("password" to password, "confirm" to true))
        siteApi.clearSession()
        user = null
        identity++
        refresh()
    }

    fun switchSite(value: String) {
        val target = originUrl(value)
        if (target == api.origin) return
        val official = runCatching { originUrl(BuildConfig.CAMPUS_ORIGIN) }.getOrNull()
        if (target == official) settings.edit().remove("site").apply()
        else settings.edit().putString("site", target.toString()).apply()
        api = CampusApi(getApplication(), target)
        user = null
        identity++
        refresh()
    }

    val defaultOrigin: String
        get() = runCatching { originUrl(BuildConfig.CAMPUS_ORIGIN).toString() }.getOrDefault(BuildConfig.CAMPUS_ORIGIN)

    val isOfficialSite: Boolean
        get() = api.origin == runCatching { originUrl(BuildConfig.CAMPUS_ORIGIN) }.getOrNull()
}

private data class Tab(val route: String, val label: String, @param:DrawableRes val icon: Int)

private val tabs = listOf(
    Tab("home", "日记", R.drawable.campus_icon_auto_stories),
    Tab("atlas", "图鉴", R.drawable.campus_icon_menu_book),
    Tab("capture", "拍照", R.drawable.campus_icon_camera_alt),
    Tab("community", "社区", R.drawable.campus_icon_forum),
    Tab("me", "我的", R.drawable.campus_icon_person_outline)
)
private val tabRoutes = tabs.map(Tab::route).toSet()

private val labels = mapOf(
    "cat/{id}" to "猫咪档案", "login" to "账号", "drafts" to "本机草稿",
    "draft/{id}" to "编辑草稿", "map" to "校园地图", "assistant" to "猫猫助手",
    "agent" to "助手设置", "album" to "我的相册", "receipt/{id}" to "目击回执",
    "surveys" to "定点观察", "updates" to "应用更新", "review" to "档案维护",
    "atlas/favorites" to "我的收藏", "sighting/{cat}/{id}" to "目击详情"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CampusApp(vm: CampusViewModel = viewModel()) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val current = entry?.destination?.route
    val activeTab = nav.activeTab()
    val density = LocalDensity.current
    val keyboardCoversBottom = WindowInsets.ime.getBottom(density) > 0
    val slideDistance = with(density) { 24.dp.roundToPx() }
    val snackbars = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val showMessage: (String) -> Unit = { message -> scope.launch { snackbars.showSnackbar(message) } }
    val context = LocalContext.current
    val settings = remember { context.getSharedPreferences("campus_native_settings", 0) }
    var pendingUpdate by remember { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(vm.api) {
        runCatching { vm.session() }
    }
    LaunchedEffect(vm.api) {
        if (BuildConfig.APPLICATION_ID != "campus.cats" || !vm.isOfficialSite) return@LaunchedEffect
        val latest = runCatching { vm.api.json("/app/version") }.getOrNull() ?: return@LaunchedEffect
        val incoming = latest.optLong("version_code")
        if (incoming > BuildConfig.VERSION_CODE.toLong() &&
            incoming > settings.getLong("dismissed_update", 0L)) {
            pendingUpdate = latest
        }
    }
    LegacyDraftMigration(vm.drafts, vm.legacyOrigin) { showMessage(it) }
    CapturePermissionIntro()

    val showBottomBar = !keyboardCoversBottom && (current == null || current in tabRoutes)
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbars) },
        topBar = {
            TopAppBar(
                title = {
                    Text(labels[current] ?: "琴园有猫", fontWeight = FontWeight.SemiBold)
                },
                navigationIcon = {
                    if (current != null && current !in tabRoutes) {
                        IconButton(onClick = { nav.popBackStack() }) {
                            Icon(painterResource(R.drawable.campus_icon_arrow_back), "返回")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        },
        bottomBar = {
            if (showBottomBar) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = tab.route == activeTab,
                            onClick = { nav.open(tab.route) },
                            icon = { Icon(painterResource(tab.icon), contentDescription = null) },
                            label = { Text(tab.label) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer
                            )
                        )
                    }
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = nav,
            startDestination = "home",
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            enterTransition = {
                if (targetState.destination.route in tabRoutes) fadeIn(tween(140))
                else fadeIn(tween(150)) + slideIntoContainer(
                    AnimatedContentTransitionScope.SlideDirection.Start, tween(180)
                ) { slideDistance }
            },
            exitTransition = { fadeOut(tween(100)) },
            popEnterTransition = {
                if (initialState.destination.route in tabRoutes) fadeIn(tween(140))
                else fadeIn(tween(150)) + slideIntoContainer(
                    AnimatedContentTransitionScope.SlideDirection.End, tween(180)
                ) { slideDistance }
            },
            popExitTransition = { fadeOut(tween(100)) }
        ) {
            composable("home") { HomeScreen(vm, nav) }
            composable("atlas") { AtlasScreen(vm, nav) }
            composable("atlas/favorites") { AtlasScreen(vm, nav, initiallyFavorites = true) }
            composable("capture") { CaptureScreen(vm, nav, null, showMessage) }
            composable("community") { CommunityScreen(vm, nav, showMessage) }
            composable("me") { MeScreen(vm, nav, showMessage) }
            composable("login") { LoginScreen(vm, nav) }
            composable("drafts") { DraftsScreen(vm, nav, showMessage) }
            composable("draft/{id}") { view -> CaptureScreen(vm, nav, view.arguments?.getString("id"), showMessage) }
            composable("map") { MapScreen(vm) }
            composable("assistant") { AssistantScreen(vm, nav, showMessage) }
            composable("agent") { AgentSettingsScreen(vm, nav, showMessage) }
            composable("album") { AlbumScreen(vm, nav) }
            composable("surveys") { SurveysScreen(vm, nav, showMessage) }
            composable("updates") { UpdatesScreen(vm, showMessage) }
            composable("review") { ReviewScreen(vm, nav, showMessage) }
            composable("cat/{id}", arguments = listOf(navArgument("id") { type = NavType.LongType })) { view ->
                CatScreen(vm, nav, view.arguments?.getLong("id") ?: 0L, showMessage)
            }
            composable("sighting/{cat}/{id}", arguments = listOf(
                navArgument("cat") { type = NavType.LongType }, navArgument("id") { type = NavType.LongType }
            )) { view ->
                SightingScreen(vm, nav, view.arguments?.getLong("cat") ?: 0L, view.arguments?.getLong("id") ?: 0L)
            }
            composable("receipt/{id}", arguments = listOf(navArgument("id") { type = NavType.LongType })) { view ->
                ReceiptScreen(vm, nav, view.arguments?.getLong("id") ?: 0L)
            }
        }
    }
    pendingUpdate?.let { latest ->
        AlertDialog(
            onDismissRequest = { pendingUpdate = null },
            title = { Text("发现新版本 " + latest.optString("version_name")) },
            text = { Text("可直接在应用内下载并覆盖安装，本机草稿和登录状态会保留。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingUpdate = null
                    nav.open("updates")
                }) { Text("立即更新") }
            },
            dismissButton = {
                TextButton(onClick = {
                    settings.edit().putLong("dismissed_update", latest.optLong("version_code")).apply()
                    pendingUpdate = null
                }) { Text("稍后") }
            }
        )
    }
}

private fun NavHostController.activeTab(): String =
    tabRoutes.firstOrNull { route ->
        route != "home" && runCatching { getBackStackEntry(route) }.isSuccess
    } ?: "home"

internal fun NavHostController.open(route: String) {
    if (currentDestination?.route == route) return
    if (route !in tabRoutes) {
        navigate(route) { launchSingleTop = true }
        return
    }

    // Save the root entry only, so returning to a tab cannot reopen a detail from it.
    val active = activeTab()
    if (currentDestination?.route != active) popBackStack(active, inclusive = false)
    if (route == active) return
    if (route == "home") {
        popBackStack("home", inclusive = false, saveState = true)
        return
    }
    navigate(route) {
        launchSingleTop = true
        popUpTo("home") { saveState = true }
        restoreState = true
    }
}

@Composable
internal fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 19.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content
    )
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Card(
        shape = RoundedCornerShape(23.dp), modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        )
    ) {
        Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp), content = content)
    }
}

@Composable
internal fun Heading(title: String, detail: String? = null) {
    Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
    if (!detail.isNullOrBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun LoginRequired(nav: NavHostController, title: String, detail: String) {
    Page {
        Heading(title, detail)
        Button(onClick = { nav.open("login") }) { Text("登录或注册") }
    }
}

private data class LoadResult(val data: JSONObject? = null, val error: String? = null)

@Composable
internal fun DataPage(vm: CampusViewModel, path: String, content: @Composable (JSONObject) -> Unit) {
    var retry by remember(path) { mutableStateOf(0) }
    key(vm.api, vm.identity, vm.revision, path, retry) {
        val result by produceState(LoadResult()) {
            try {
                val api = vm.api
                val guest = vm.user == null
                val canCache = guest && (path == "/home" || path == "/journal")
                val data = try {
                    api.json(path).also { if (canCache) vm.drafts.cache(api.origin.toString(), path, it) }
                } catch (error: java.io.IOException) {
                    if (!canCache || error is ApiError) throw error
                    vm.drafts.cached(api.origin.toString(), path) ?: throw error
                }
                value = LoadResult(data = data)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                value = LoadResult(error = error.userMessage())
            }
        }
        result.data?.let { content(it) } ?: Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val error = result.error
            if (error == null) CircularProgressIndicator()
            else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(error, modifier = Modifier.padding(horizontal = 18.dp))
                Button(onClick = { retry++ }) { Text("重试") }
            }
        }
    }
}

@Composable
internal fun CampusPhoto(vm: CampusViewModel, path: String, label: String, modifier: Modifier = Modifier.height(155.dp)) {
    val bitmap by produceState<Bitmap?>(null, path, vm.api, vm.identity) {
        value = null
        if (path.isNotBlank()) value = vm.api.image(path)
    }
    Box(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image == null) Icon(painterResource(R.drawable.campus_icon_pets), null, tint = MaterialTheme.colorScheme.primary)
        else Image(image.asImageBitmap(), label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

internal fun Exception.userMessage(): String = when (this) {
    is ApiError, is IllegalArgumentException -> message ?: "请核对当前输入。"
    else -> "暂时无法完成操作，请检查网络或稍后重试。"
}

internal fun campusTime(raw: String): String = runCatching {
    DateTimeFormatter.ofPattern("M月d日 HH:mm").withZone(ZoneId.of("Asia/Shanghai")).format(Instant.parse(raw))
}.getOrDefault(raw)

internal fun endingAt(seconds: Long): String =
    campusTime(Instant.ofEpochSecond(seconds).toString())

@Composable
internal fun InlineActions(content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        content()
    }
}
