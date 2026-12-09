package campus.cats

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.SystemClock
import android.util.Patterns
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun HomeScreen(vm: CampusViewModel, nav: NavHostController) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    DataPage(vm, "/home") { home ->
        Page {
            val headline = home.items("cats").firstOrNull()
            val statsText = "沈阳理工大学 · ${home.optJSONObject("stats")?.optInt("cats") ?: 0} 只已记录"
            if (isLandscape && headline != null) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Forest),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CampusPhoto(vm, headline.text("photo_url"), headline.text("name"), Modifier.weight(1f).height(168.dp))
                    Column(Modifier.weight(1f).padding(19.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("校园猫日记", color = Color.White, style = MaterialTheme.typography.headlineSmall)
                        Text(statsText, color = Color(0xFFDCE9DC))
                        OutlinedButton(onClick = { nav.open("cat/" + headline.optLong("id")) }) {
                            Text("认识" + headline.text("name"), color = Color.White)
                        }
                    }
                }
            } else {
                Column(Modifier.clip(RoundedCornerShape(28.dp)).background(Forest)) {
                    headline?.let {
                        CampusPhoto(vm, it.text("photo_url"), it.text("name"), Modifier.height(216.dp))
                    }
                    Column(Modifier.padding(19.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("校园猫日记", color = Color.White, style = MaterialTheme.typography.headlineMedium)
                        Text(statsText, color = Color(0xFFDCE9DC))
                        headline?.let {
                            TextButton(onClick = { nav.open("cat/" + it.optLong("id")) }) {
                                Text("认识" + it.text("name") + " →", color = Color.White)
                            }
                        }
                    }
                }
            }
            InlineActions {
                OutlinedButton(onClick = { nav.open("map") }) { Text("足迹地图") }
                OutlinedButton(onClick = { nav.open("assistant") }) { Text("猫猫助手") }
            }
            val journalApi = vm.api
            var recent by remember(journalApi, vm.identity, vm.revision) { mutableStateOf<List<JSONObject>>(emptyList()) }
            androidx.compose.runtime.LaunchedEffect(journalApi, vm.identity, vm.revision) {
                recent = runCatching { journalApi.json("/journal").items("recent") }.getOrDefault(emptyList())
            }
            if (recent.isNotEmpty()) Heading("最近见到了谁")
            recent.forEach { sighting ->
                Panel {
                    Text(sighting.text("cat_name"), style = MaterialTheme.typography.titleMedium)
                    Text(listOf(sighting.text("area"), campusTime(sighting.text("observed_at"))).joinToString(" · "))
                    if (sighting.text("note").isNotEmpty()) Text(sighting.text("note"))
                    TextButton(onClick = { nav.open("cat/" + sighting.optLong("cat_id")) }) { Text("打开图鉴 →") }
                }
            }
        }
    }
}

@Composable
internal fun AtlasScreen(vm: CampusViewModel, nav: NavHostController, initiallyFavorites: Boolean = false) {
    var query by rememberSaveable { mutableStateOf("") }
    var favoriteOnly by rememberSaveable { mutableStateOf(initiallyFavorites) }
    DataPage(vm, "/home") { home ->
        var favoriteIds by remember(vm.api, vm.identity, vm.revision) { mutableStateOf(emptySet<String>()) }
        androidx.compose.runtime.LaunchedEffect(vm.api, vm.identity, vm.revision, favoriteOnly) {
            if (favoriteOnly && vm.user != null) {
                favoriteIds = runCatching { vm.api.json("/journal").strings("favorite_ids").toSet() }.getOrDefault(emptySet())
            }
        }
        val cats = home.items("cats").filter { cat ->
            (!favoriteOnly || cat.text("id") in favoriteIds) &&
                (listOf(cat.text("name"), cat.text("coat"), cat.text("area"), cat.text("breed")) + cat.strings("aliases"))
                    .any { it.contains(query.trim(), ignoreCase = true) }
        }
        Page {
            Heading("猫咪图鉴")
            Entry(
                label = "搜索猫名、别名、花色或地点",
                value = query,
                trailing = if (query.isNotEmpty()) ({
                    IconButton(onClick = { query = "" }) {
                        Icon(painterResource(R.drawable.campus_icon_close), "清空搜索")
                    }
                }) else null,
            ) { query = it }
            if (vm.user != null) FilterChip(favoriteOnly, { favoriteOnly = !favoriteOnly }, { Text("只看收藏") })
            if (cats.isEmpty()) Text("没有符合条件的档案。")
            cats.forEach { cat ->
                Card(
                    onClick = { nav.open("cat/" + cat.optLong("id")) },
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    CampusPhoto(vm, cat.text("thumbnail_url"), cat.text("name"))
                    Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(cat.text("name"), style = MaterialTheme.typography.titleLarge)
                        Text(
                            listOf(cat.text("area"), cat.text("coat")).filter(String::isNotBlank).joinToString(" · "),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (cat.strings("aliases").isNotEmpty()) Text(cat.strings("aliases").joinToString("、"))
                    }
                }
            }
        }
    }
}

@Composable
internal fun CatScreen(vm: CampusViewModel, nav: NavHostController, id: Long, notice: (String) -> Unit) {
    val action = rememberAction(notice)
    var alias by rememberSaveable(id) { mutableStateOf("") }
    DataPage(vm, "/cats/$id") { response ->
        val cat = response.optJSONObject("cat") ?: return@DataPage
        val saved = cat.optBoolean("saved")
        Page {
            CampusPhoto(vm, cat.text("photo_url"), cat.text("name"), Modifier.height(225.dp).clip(RoundedCornerShape(22.dp)))
            Heading(cat.text("name"), listOf(cat.text("coat"), cat.text("area")).filter(String::isNotBlank).joinToString(" · "))
            if (cat.text("breed_status") == "verified") Text("已认证品种 · " + cat.text("breed"))
            if (cat.text("temperament").isNotBlank()) Text(cat.text("temperament"))
            if (cat.strings("aliases").isNotEmpty()) Text("也叫 " + cat.strings("aliases").joinToString("、"))
            if (vm.user != null) {
                OutlinedButton(enabled = !action.busy, onClick = {
                    action.run {
                        vm.api.json("/cats/$id/favorite", jsonOf("saved" to !saved))
                        vm.refresh()
                    }
                }) { Text(if (saved) "取消收藏" else "收藏") }
                Panel {
                    Entry("建议别名", alias) { alias = it }
                    Button(enabled = !action.busy && alias.isNotBlank(), onClick = {
                        action.run {
                            vm.api.json("/cats/$id/aliases", jsonOf("name" to alias.trim()))
                            alias = ""
                            notice("别名已提交。")
                            vm.refresh()
                        }
                    }) { Text("提交别名") }
                }
                if (vm.user?.text("role") == "reviewer") CatMaintenance(vm, nav, cat, notice)
            } else TextButton(onClick = { nav.open("login") }) { Text("登录后收藏或建议别名") }
            if (response.items("sightings").isNotEmpty()) Heading("目击记录")
            response.items("sightings").forEach { sighting ->
                Panel {
                    CampusPhoto(vm, sighting.text("thumbnail_url").ifBlank { "/media/thumb/${sighting.optLong("id")}.jpg" }, cat.text("name"))
                    Text(listOf(sighting.text("area"), campusTime(sighting.text("observed_at"))).joinToString(" · "))
                    if (sighting.text("note").isNotBlank()) Text(sighting.text("note"))
                    TextButton(onClick = { nav.open("sighting/$id/${sighting.optLong("id")}") }) { Text("查看目击详情") }
                    if (vm.user?.text("role") == "reviewer") SightingMaintenance(vm, id, sighting.optLong("id"), notice)
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
internal fun LoginScreen(vm: CampusViewModel, nav: NavHostController) {
    val context = LocalContext.current
    DisposableEffect(context) {
        val window = context.findActivity()?.window
        val alreadySecure = (window?.attributes?.flags ?: 0) and WindowManager.LayoutParams.FLAG_SECURE != 0
        if (!alreadySecure) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (!alreadySecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    var error by remember { mutableStateOf("") }
    val action = rememberAction { error = it }
    var mode by rememberSaveable { mutableStateOf("login") }
    var email by rememberSaveable { mutableStateOf("") }
    var nickname by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var supplied by remember { mutableStateOf("") }
    var recovery by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var agreedPrivacy by rememberSaveable { mutableStateOf(false) }
    var showPrivacy by rememberSaveable { mutableStateOf(false) }
    var sentTo by rememberSaveable(vm.identity) { mutableStateOf("") }
    var resendAt by rememberSaveable(vm.identity) { mutableStateOf(0L) }
    var resendIn by remember { mutableStateOf(0L) }
    val normalizedEmail = email.trim().lowercase()
    LaunchedEffect(resendAt, normalizedEmail, sentTo) {
        do {
            val remaining = if (normalizedEmail == sentTo) resendAt - SystemClock.elapsedRealtime() else 0L
            resendIn = ((remaining + 999) / 1000).coerceIn(0, 60)
            if (resendIn > 0) delay(250)
        } while (resendIn > 0)
    }
    Page {
        Heading(when (mode) { "register" -> "创建观察账号"; "recover" -> "重设密码"; else -> "登录琴园有猫" })
        if (recovery.isNotBlank()) {
            Panel {
                Text("账号恢复码", fontWeight = FontWeight.SemiBold)
                androidx.compose.foundation.text.selection.SelectionContainer { Text(recovery) }
                Text("请保存到私人密码管理器，离开页面后无法再次查看。")
                Button(onClick = { recovery = ""; nav.popBackStack() }) { Text("已保存，继续") }
            }
        } else {
            InlineActions {
                listOf("login" to "登录", "register" to "注册", "recover" to "找回密码").forEach { (key, label) ->
                    FilterChip(
                        selected = mode == key,
                        onClick = {
                            if (!action.busy && mode != key) {
                                mode = key
                                password = ""
                                supplied = ""
                                error = ""
                            }
                        },
                        label = { Text(label) },
                    )
                }
            }
            Entry("邮箱", email) {
                if (email.trim().lowercase() != it.trim().lowercase()) code = ""
                email = it
            }
            if (mode == "register") {
                Entry("昵称", nickname) { nickname = it }
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.filter { char -> char in '0'..'9' }.take(6) },
                    label = { Text("六位邮箱验证码") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(enabled = !action.busy && resendIn == 0L &&
                    Patterns.EMAIL_ADDRESS.matcher(normalizedEmail).matches(), onClick = {
                    action.run {
                        error = ""
                        val destination = normalizedEmail
                        vm.api.json("/register/code", jsonOf("email" to destination))
                        sentTo = destination
                        resendAt = SystemClock.elapsedRealtime() + 60_000
                        code = ""
                    }
                }) { Text(if (resendIn > 0) "${resendIn} 秒后重发" else "发送验证码") }
                if (sentTo == normalizedEmail && sentTo.isNotBlank()) Text("请查收邮箱中的验证码。")
            }
            if (mode == "recover") {
                Entry(
                    label = "恢复码",
                    value = supplied,
                    secret = true,
                    supporting = "请输入注册账号时生成的恢复码；如遗失请联系校园维护员协助重置。",
                ) { supplied = it }
            }
            Entry(
                label = if (mode == "recover") "新密码" else "密码",
                value = password,
                secret = true,
                supporting = if (mode == "register") "建议使用 8 位以上字母与数字组合" else null,
            ) { password = it }
            if (mode == "register") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = agreedPrivacy, enabled = !action.busy, onCheckedChange = { agreedPrivacy = it })
                    Text("已阅读并同意", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { showPrivacy = true }) { Text("《隐私与服务说明》") }
                }
            }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            Button(
                enabled = !action.busy && email.isNotBlank() && password.isNotBlank() &&
                    (mode != "register" || (nickname.isNotBlank() && code.length == 6 && agreedPrivacy)) &&
                    (mode != "recover" || supplied.isNotBlank()),
                onClick = {
                    action.run {
                        error = ""
                        val payload = jsonOf("email" to email.trim(), "password" to password,
                            "nickname" to nickname.trim(), "recovery_code" to supplied.trim())
                        if (mode == "register") payload.put("verification_code", code)
                        recovery = vm.signIn(mode, payload)
                        password = ""
                        supplied = ""
                        code = ""
                        if (recovery.isBlank()) nav.popBackStack()
                    }
                }
            ) { Text(if (action.busy) "请稍候…" else if (mode == "login") "登录" else if (mode == "register") "注册并登录" else "重设并登录") }
        }
    }
    if (showPrivacy) CampusPrivacyDialog { showPrivacy = false }
}

@Composable
internal fun Entry(
    label: String,
    value: String,
    secret: Boolean = false,
    singleLine: Boolean = true,
    errorText: String? = null,
    supporting: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    onChange: (String) -> Unit,
) {
    var revealed by rememberSaveable { mutableStateOf(false) }
    val helper = errorText?.takeIf(String::isNotBlank) ?: supporting?.takeIf(String::isNotBlank)
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = singleLine,
        isError = !errorText.isNullOrBlank(),
        supportingText = if (helper != null) ({ Text(helper) }) else null,
        trailingIcon = when {
            trailing != null -> trailing
            secret && value.isNotEmpty() -> ({
                TextButton(onClick = { revealed = !revealed }) {
                    Text(if (revealed) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium)
                }
            })
            else -> null
        },
        visualTransformation = if (secret && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
        modifier = Modifier.fillMaxWidth(),
    )
}

internal class ScreenAction(
    private val launch: (suspend () -> Unit) -> Unit,
    private val notice: (String) -> Unit
) {
    var busy by mutableStateOf(false)
        private set

    fun run(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        launch {
            try {
                work()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                notice(error.userMessage())
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun rememberAction(notice: (String) -> Unit): ScreenAction {
    val scope = rememberCoroutineScope()
    val latestNotice by androidx.compose.runtime.rememberUpdatedState(notice)
    return remember(scope) {
        ScreenAction({ task -> scope.launch { task() } }, { message -> latestNotice(message) })
    }
}

@Composable
internal fun MeScreen(vm: CampusViewModel, nav: NavHostController, notice: (String) -> Unit) {
    val action = rememberAction(notice)
    var siteDialog by rememberSaveable { mutableStateOf(false) }
    var site by rememberSaveable { mutableStateOf(vm.api.origin.toString()) }
    var siteError by rememberSaveable { mutableStateOf("") }
    var showPrivacy by rememberSaveable { mutableStateOf(false) }
    var deleteDialog by rememberSaveable { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    val user = vm.user

    @Composable
    fun MenuRow(title: String, subtitle: String? = null, onClick: () -> Unit) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    @Composable
    fun More() {
        val serverSubtitle = vm.api.origin.host + if (vm.isOfficialSite) "（官方默认）" else "（自定义站点）"
        Panel {
            MenuRow("本机草稿", "管理待提交的本地目击草稿") { nav.open("drafts") }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            MenuRow("定点观察", "记录十分钟内区域同时出现猫数") { nav.open("surveys") }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            MenuRow("检查应用更新", "当前版本 ${BuildConfig.VERSION_NAME}") { nav.open("updates") }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            MenuRow("校园服务器", serverSubtitle) {
                site = vm.api.origin.toString()
                siteError = ""
                siteDialog = true
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            MenuRow("隐私与服务说明", "相机、定位、高德地图与数据权利") { showPrivacy = true }
        }
    }

    if (user == null) {
        Page {
            Heading("我的手记", "登录后可管理目击并查看校园猫相册。")
            Button(onClick = { nav.open("login") }) { Text("登录或注册") }
            More()
        }
    } else {
        DataPage(vm, "/me") { data ->
            Page {
                val profile = data.optJSONObject("profile")
                val badges = profileBadges(data)
                val sightings = data.items("sightings").filter { it.optLong("frame_id") > 0 }
                    .distinctBy { it.optLong("frame_id") }
                ProfileOverview(vm, user, data, profile, badges, sightings.size, action, notice)
                ProfileBadgeWall(badges)
                InlineActions {
                    TextButton(onClick = { nav.open("album") }) { Text("猫册与重遇卡") }
                    TextButton(onClick = { nav.open("atlas/favorites") }) { Text("收藏") }
                }
                if (data.optInt("community_inbox") > 0) {
                    Button(onClick = { nav.open("community") }) { Text("${data.optInt("community_inbox")} 项待参与辨认或命名") }
                }
                data.items("community_notifications").forEach {
                    Panel { Text(it.text("title"), fontWeight = FontWeight.SemiBold); Text(it.text("message")) }
                }
                Heading("我的目击")
                if (sightings.isEmpty()) {
                    Text("还没有目击记录。")
                } else {
                    var showAll by rememberSaveable(vm.identity) { mutableStateOf(false) }
                    (if (showAll) sightings else sightings.take(3)).forEach { item ->
                        Panel {
                            Text(item.text("area"), fontWeight = FontWeight.SemiBold)
                            Text(campusTime(item.text("observed_at")))
                            TextButton(onClick = { nav.open("receipt/${item.optLong("frame_id")}") }) { Text("查看回执") }
                        }
                    }
                    if (sightings.size > 3) TextButton(onClick = { showAll = !showAll }) {
                        Text(if (showAll) "收起目击" else "全部目击")
                    }
                }
                Panel {
                    Text("账号设置", style = MaterialTheme.typography.titleMedium)
                    Text(user.text("email"), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { nav.open("agent") }) { Text("猫猫助手设置") }
                    if (user.text("role") == "reviewer") TextButton(onClick = { nav.open("review") }) { Text("档案维护") }
                    TextButton(enabled = !action.busy, onClick = { action.run { vm.signOut() } }) { Text("退出账号") }
                    TextButton(enabled = !action.busy, onClick = { deleteDialog = true }) { Text("注销账号") }
                }
                More()
            }
        }
    }
    if (siteDialog) {
        val defaultSite = vm.defaultOrigin
        val candidateOrigin = remember(site) { runCatching { originUrl(site) }.getOrNull() }
        val officialOrigin = remember(defaultSite) { runCatching { originUrl(defaultSite) }.getOrNull() }
        val isCustomCandidate = candidateOrigin != null && candidateOrigin != officialOrigin
        val differsFromDefault = site.trim().removeSuffix("/") != defaultSite.removeSuffix("/")
        AlertDialog(
            onDismissRequest = { siteDialog = false; siteError = "" },
            title = { Text("校园服务器") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Entry(
                        label = "HTTPS 地址",
                        value = site,
                        errorText = siteError,
                        supporting = "官方默认地址：$defaultSite",
                        trailing = if (site.isNotEmpty()) ({
                            IconButton(onClick = { site = ""; siteError = "" }) {
                                Icon(painterResource(R.drawable.campus_icon_close), "清空地址")
                            }
                        }) else null,
                    ) {
                        site = it
                        if (siteError.isNotEmpty()) siteError = ""
                    }
                    if (differsFromDefault) {
                        OutlinedButton(onClick = {
                            site = defaultSite
                            siteError = ""
                        }) {
                            Text("恢复默认服务器")
                        }
                    }
                    if (isCustomCandidate) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Text(
                                "安全提示：切换至非官方服务器后，账号凭据与上传照片将发送至该站点，且应用内自动更新将停用。请仅使用受信任的校内部署地址。",
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val validated = runCatching { originUrl(site) }
                    validated.fold(
                        onSuccess = {
                            siteError = ""
                            vm.switchSite(it.toString())
                            siteDialog = false
                            notice(if (vm.isOfficialSite) "已恢复官方默认服务器。" else "已切换至 ${it.host}。")
                        },
                        onFailure = { err ->
                            siteError = err.message ?: "请输入有效的 HTTPS 站点地址。"
                        }
                    )
                }) { Text(if (isCustomCandidate) "确认切换" else "保存") }
            },
            dismissButton = {
                TextButton(onClick = { siteDialog = false; siteError = "" }) { Text("取消") }
            }
        )
    }
    if (showPrivacy) CampusPrivacyDialog { showPrivacy = false }
    if (deleteDialog) AlertDialog(
        onDismissRequest = { if (!action.busy) { deleteDialog = false; password = "" } },
        title = { Text("注销当前账号？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("请确认后输入账号密码。此操作无法撤销。")
                Entry("账号密码", password, secret = true) { password = it }
            }
        },
        confirmButton = {
            TextButton(enabled = password.isNotBlank() && !action.busy, onClick = {
                action.run { vm.deleteAccount(password); password = ""; deleteDialog = false }
            }) { Text("确认注销") }
        },
        dismissButton = { TextButton(onClick = { deleteDialog = false; password = "" }) { Text("取消") } }
    )
}

@Composable
internal fun CommunityScreen(vm: CampusViewModel, nav: NavHostController, notice: (String) -> Unit) {
    if (vm.user == null) {
        LoginRequired(nav, "校园辨认", "登录后可以参与限时投票，为确认的新猫命名。")
        return
    }
    var page by rememberSaveable { mutableStateOf(0) }
    val action = rememberAction(notice)
    DataPage(vm, if (page == 0) "/community" else "/community/page/$page") { result ->
        Page {
            Heading("校园辨认", "投票持续 24 小时，截止后系统自动结算。")
            if (result.items("topics").isEmpty()) Text("暂时没有辨认活动。")
            result.items("topics").forEach { topic ->
                val id = topic.optLong("id")
                val state = topic.text("state")
                val title = when (state) {
                    "poll" -> "这次遇见的是谁？"
                    "private_name" -> "给你发现的新猫命名"
                    "public_name" -> "为新猫起一个名字"
                    "named" -> topic.text("name").ifBlank { "已命名" }
                    "cancelled" -> "辨认已取消"
                    else -> "辨认已结束"
                }
                var name by rememberSaveable(id) { mutableStateOf("") }
                Panel {
                    Heading(title, topic.text("area"))
                    if (state != "cancelled") CampusPhoto(vm, "/media/thumb/$id.jpg", "投票目击照片")
                    if (state == "poll") {
                        Text("截止于 ${endingAt(topic.optLong("closes"))}")
                        val voted = topic.text("voted")
                        val distribution = topic.optJSONObject("distribution")
                        topic.items("options").forEach { option ->
                            val choice = option.text("key")
                            val score = distribution?.optDouble(choice, 0.0) ?: 0.0
                            OutlinedButton(
                                enabled = !action.busy && voted.isBlank() && option.optBoolean("available"),
                                onClick = {
                                    action.run {
                                        vm.api.json("/community/$id/vote", jsonOf("choice" to choice))
                                        vm.refresh()
                                    }
                                }
                            ) {
                                Text(option.text("label") + if (voted == choice) " · 已投票" else if (score > 0) " · ${(score * 100).toInt()}%" else "")
                            }
                        }
                    } else if (state == "private_name" || state == "public_name") {
                        Entry("图鉴名称", name) { name = it }
                        Button(enabled = !action.busy && name.isNotBlank(), onClick = {
                            action.run {
                                vm.api.json("/community/$id/name", jsonOf("name" to name.trim()))
                                vm.refresh()
                            }
                        }) { Text("确认命名") }
                    } else {
                        topic.items("options").filterNot { it.isNull("votes") }.forEach {
                            Text("${it.text("label")} · ${it.optInt("votes")} 票")
                        }
                        val cat = topic.optLong("cat_id")
                        if (cat > 0) TextButton(onClick = { nav.open("cat/$cat") }) { Text("查看猫咪档案") }
                    }
                }
            }
            InlineActions {
                if (page > 0) OutlinedButton(onClick = { page-- }) { Text("上一页") }
                if (result.optBoolean("more")) OutlinedButton(onClick = { page++ }) { Text("下一页") }
            }
        }
    }
}
