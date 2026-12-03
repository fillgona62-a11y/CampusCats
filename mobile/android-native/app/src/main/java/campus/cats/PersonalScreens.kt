package campus.cats

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.navigation.NavHostController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID

@Composable
internal fun AssistantScreen(vm: CampusViewModel, nav: NavHostController, notice: (String) -> Unit) {
    val context = LocalContext.current
    val action = rememberAction(notice)
    var message by rememberSaveable(vm.identity) { mutableStateOf("") }
    var history by remember(vm.identity) { mutableStateOf(listOf<JSONObject>()) }
    var cards by remember(vm.identity) { mutableStateOf(listOf<JSONObject>()) }
    var photo by rememberSaveable(vm.identity) { mutableStateOf("") }
    var consent by rememberSaveable(vm.identity) { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) action.run {
            val path = preparePhoto(context, uri)
            if (photo.isNotBlank()) File(photo).delete()
            photo = path.path
            consent = false
        }
    }
    Page {
        Heading("猫猫助手", "问问哪儿有猫，或选一张猫咪照片联合查图。")
        if (vm.user != null) TextButton(onClick = { nav.open("agent") }) { Text("助手设置") }
        history.forEach { turn ->
            Panel {
                Text(if (turn.text("role") == "user") "你" else "猫猫助手", fontWeight = FontWeight.SemiBold)
                Text(turn.text("content"))
            }
        }
        cards.forEach { card ->
            val id = card.optLong("id")
            if (id > 0) TextButton(onClick = { nav.open("cat/$id") }) { Text(card.text("name")) }
        }
        Entry("输入问题", message, singleLine = false) { if (!action.busy) message = it }
        OutlinedButton(enabled = !action.busy, onClick = {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }) { Text(if (photo.isBlank()) "添加照片" else "更换照片") }
        if (photo.isNotBlank()) {
            InlineActions {
                Checkbox(consent, { consent = it }, enabled = !action.busy)
                Text("同意上传照片做云端联合识别")
            }
            TextButton(enabled = !action.busy, onClick = { File(photo).delete(); photo = ""; consent = false }) { Text("移除附件") }
        }
        Button(
            enabled = !action.busy && (message.isNotBlank() || photo.isNotBlank()) && (photo.isBlank() || consent),
            onClick = {
                action.run {
                    val payload = jsonOf("message" to message.trim(), "history" to JSONArray(history.takeLast(8)))
                    val attachment = photo.takeIf(String::isNotBlank)?.let(::File)
                    if (attachment != null) {
                        payload.put("photo", photoData(attachment))
                        payload.put("cloud_photo", true)
                        payload.put("require_combined", true)
                    }
                    val response = vm.api.json("/agent/chat", payload)
                    history = (history + jsonOf("role" to "user", "content" to message.trim().ifBlank { "查询一张猫咪照片" })
                        + jsonOf("role" to "assistant", "content" to response.text("reply"))).takeLast(24)
                    cards = response.items("cards")
                    message = ""
                    attachment?.delete()
                    photo = ""
                    consent = false
                }
            }
        ) { Text(if (action.busy) "正在查询…" else "发送") }
    }
}

@Composable
internal fun AgentSettingsScreen(vm: CampusViewModel, nav: NavHostController, notice: (String) -> Unit) {
    val user = vm.user
    if (user == null) {
        LoginRequired(nav, "助手设置", "登录后可接入个人模型。")
        return
    }
    DataPage(vm, "/agent/settings") { data ->
        var scope by rememberSaveable(vm.identity) { mutableStateOf("personal") }
        val saved = data.optJSONObject(scope)
        val action = rememberAction(notice)
        var url by remember(scope) { mutableStateOf(saved?.text("base_url").orEmpty()) }
        var chat by remember(scope) { mutableStateOf(saved?.text("chat_model").orEmpty()) }
        var vision by remember(scope) { mutableStateOf(saved?.text("vision_model").orEmpty()) }
        var protocol by remember(scope) { mutableStateOf(saved?.text("protocol").orEmpty().ifBlank { "tools" }) }
        var key by remember(scope) { mutableStateOf("") }
        fun save(operation: String) {
            action.run {
                vm.api.json("/agent/settings", jsonOf("scope" to scope, "action" to operation,
                    "base_url" to url.trim(), "chat_model" to chat.trim(), "vision_model" to vision.trim(),
                    "protocol" to protocol, "api_key" to key.trim()))
                notice(when (operation) { "test" -> "模型连接测试通过。"; "remove" -> "配置已移除。"; else -> "配置已保存。" })
                if (operation != "test") { key = ""; vm.refresh() }
            }
        }
        Page {
            Heading("助手设置")
            if (user.text("role") == "reviewer") InlineActions {
                FilterChip(scope == "personal", { scope = "personal" }, { Text("个人配置") })
                FilterChip(scope == "shared", { scope = "shared" }, { Text("校园共用") })
            }
            Entry("API 地址（HTTPS）", url) { url = it }
            Entry("对话模型", chat) { chat = it }
            Entry("视觉模型（可选）", vision) { vision = it }
            Entry(if (saved == null) "API Key" else "API Key（留空保留）", key, secret = true) { key = it }
            InlineActions {
                FilterChip(protocol == "tools", { protocol = "tools" }, { Text("工具调用") })
                FilterChip(protocol == "chat", { protocol = "chat" }, { Text("对话协议") })
            }
            InlineActions {
                Button(enabled = !action.busy && url.isNotBlank() && chat.isNotBlank(), onClick = { save("save") }) {
                    Text("保存")
                }
                OutlinedButton(enabled = !action.busy && url.isNotBlank() && chat.isNotBlank(), onClick = { save("test") }) {
                    Text("测试连接")
                }
            }
            if (saved != null) TextButton(enabled = !action.busy, onClick = { save("remove") }) { Text("移除配置") }
        }
    }
}

@Composable
internal fun AlbumScreen(vm: CampusViewModel, nav: NavHostController) {
    val context = LocalContext.current
    if (vm.user == null) {
        LoginRequired(nav, "我的相册", "登录后可查看重遇卡。")
        return
    }
    DataPage(vm, "/me/album") { album ->
        val siteApi = vm.api
        var reunions by remember(siteApi, vm.identity, vm.revision) { mutableStateOf(emptyList<JSONObject>()) }
        var message by remember { mutableStateOf("") }
        val sharing = rememberAction { message = it }
        androidx.compose.runtime.LaunchedEffect(siteApi, vm.identity, vm.revision) {
            reunions = runCatching { siteApi.json("/me").items("reunions") }.getOrDefault(emptyList())
        }
        Page {
            Heading("我的相册", "${album.optInt("campus_total")} 只校园猫，${album.optInt("pending")} 条目击待辨认。")
            if (message.isNotBlank()) Text(message)
            if (reunions.isNotEmpty()) Heading("重遇卡")
            reunions.forEach { card ->
                val name = card.text("cat_name")
                Panel {
                    Heading(name, "时隔 ${card.optInt("days")} 天再次遇见")
                    CampusPhoto(vm, card.text("last_photo_url"), "这次见到的$name", Modifier.height(165.dp))
                    InlineActions {
                        TextButton(onClick = { nav.open("cat/" + card.optLong("cat_id")) }) { Text("查看档案") }
                        OutlinedButton(enabled = !sharing.busy, onClick = {
                            sharing.run { shareReunion(context, siteApi, card) }
                        }) { Text("分享重遇卡") }
                    }
                }
            }
            if (album.items("visits").isEmpty() && reunions.isEmpty()) Text("相册还没有已确认的目击。")
            album.items("visits").forEach { trip ->
                Panel {
                    Heading(trip.text("name"), trip.text("area") + " · " + trip.optInt("encounters") + " 次遇见")
                    CampusPhoto(vm, "/media/thumb/${trip.optLong("sighting_id")}.jpg", trip.text("name"))
                    TextButton(onClick = { nav.open("receipt/" + trip.optLong("frame_id")) }) { Text("查看回执") }
                }
            }
        }
    }
}

private suspend fun shareReunion(context: Context, api: CampusApi, card: JSONObject) {
    val first = api.image(card.text("first_photo_url"))
    val last = api.image(card.text("last_photo_url"))
    require(first != null && last != null) { "需要加载两张目击照后才能分享。请检查网络。" }
    val uri = withContext(Dispatchers.IO) {
        val image = Bitmap.createBitmap(720, 480, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(AndroidColor.rgb(255, 248, 238))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            color = AndroidColor.rgb(40, 68, 55)
            textSize = 38f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText(card.text("cat_name").take(16) + " · 重遇", 30f, 62f, paint)
        canvas.drawBitmap(first, null, Rect(30, 100, 350, 380), paint)
        canvas.drawBitmap(last, null, Rect(370, 100, 690, 380), paint)
        paint.textSize = 24f
        canvas.drawText(campusTime(card.text("first_at")), 30f, 416f, paint)
        canvas.drawText(campusTime(card.text("last_at")), 370f, 416f, paint)
        canvas.drawText("琴园有猫 · 相隔 ${card.optInt("days")} 天", 30f, 454f, paint)
        val directory = File(context.cacheDir, "cards").apply { mkdirs() }
        val target = File.createTempFile("reunion-", ".jpg", directory)
        target.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 88, it)) }
        image.recycle()
        first.recycle()
        last.recycle()
        FileProvider.getUriForFile(context, "${context.packageName}.files", target)
    }
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
        type = "image/jpeg"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }, "分享重遇卡"))
}

@Composable
internal fun ReceiptScreen(vm: CampusViewModel, nav: NavHostController, id: Long) {
    if (vm.user == null) {
        LoginRequired(nav, "目击回执", "登录后可查看自己的照片和处理结果。")
        return
    }
    DataPage(vm, "/me/frames/$id") { frame ->
        Page {
            Heading("目击回执", frame.text("area") + " · " + campusTime(frame.text("observed_at")))
            CampusPhoto(vm, "/media/frame/$id.jpg", "目击原图", Modifier.height(220.dp))
            frame.items("sightings").forEach { sighting ->
                Panel {
                    val cat = sighting.optLong("cat_id")
                    Text(sighting.text("cat_name").ifBlank { "目击 #${sighting.optLong("id")}" }, fontWeight = FontWeight.SemiBold)
                    Text(when (sighting.text("status")) { "confirmed" -> "已归档"; "rejected" -> "未收录"; else -> "等待辨认" })
                    if (sighting.optInt("encounter_number") > 0) Text("第 ${sighting.optInt("encounter_number")} 次遇见")
                    if (cat > 0) TextButton(onClick = { nav.open("cat/$cat") }) { Text("查看猫咪档案") }
                }
            }
            Button(onClick = { nav.open("community") }) { Text("打开社区辨认") }
        }
    }
}

@Composable
internal fun SurveysScreen(vm: CampusViewModel, nav: NavHostController, notice: (String) -> Unit) {
    var area by rememberSaveable(vm.identity) { mutableStateOf("") }
    var peak by rememberSaveable(vm.identity) { mutableStateOf("") }
    val action = rememberAction(notice)
    DataPage(vm, "/surveys") { board ->
        val active = board.optJSONObject("active")
        Page {
            Heading("十分钟定点观察", "记录某片区域在十分钟内同时出现的最多猫数。")
            Text("本周从 ${board.text("week_start")} 开始")
            if (vm.user == null) {
                TextButton(onClick = { nav.open("login") }) { Text("登录后开始观察") }
            } else if (active == null) {
                Entry("观察区域", area) { area = it }
                Button(enabled = area.isNotBlank() && !action.busy, onClick = {
                    action.run {
                        vm.api.json("/surveys/start", jsonOf("area" to area.trim(), "request_id" to UUID.randomUUID().toString()))
                        vm.refresh()
                    }
                }) { Text("开始观察") }
            } else {
                val id = active.optLong("id")
                val end = active.optLong("started") + board.optLong("duration")
                Panel {
                    Text(active.text("area"), fontWeight = FontWeight.SemiBold)
                    Text("${endingAt(end)} 后可以提交。")
                    Entry("同时出现的最多猫数", peak) { peak = it }
                    InlineActions {
                        Button(enabled = !action.busy && peak.toIntOrNull() in 0..999, onClick = {
                            action.run {
                                vm.api.json("/surveys/$id/finish", jsonOf("peak" to peak.toInt()))
                                peak = ""
                                vm.refresh()
                            }
                        }) { Text("提交") }
                        TextButton(enabled = !action.busy, onClick = {
                            action.run { vm.api.json("/surveys/$id/withdraw", JSONObject()); vm.refresh() }
                        }) { Text("撤销") }
                    }
                }
            }
            board.items("areas").forEach { row ->
                Panel {
                    Text(row.text("area"), fontWeight = FontWeight.SemiBold)
                    Text("本周 ${row.optInt("visits")} 次观察，${row.optInt("seen")} 次见到猫")
                    if (!row.isNull("peak")) Text("同时最多 ${row.optInt("peak")} 只")
                }
            }
        }
    }
}
