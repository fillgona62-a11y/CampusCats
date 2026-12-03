package campus.cats

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

private val presets = listOf(
    R.drawable.avatar_01, R.drawable.avatar_02, R.drawable.avatar_03,
    R.drawable.avatar_04, R.drawable.avatar_05, R.drawable.avatar_06,
    R.drawable.avatar_07, R.drawable.avatar_08, R.drawable.avatar_09,
    R.drawable.avatar_10, R.drawable.avatar_11, R.drawable.avatar_12,
    R.drawable.avatar_13, R.drawable.avatar_14, R.drawable.avatar_15,
    R.drawable.avatar_16, R.drawable.avatar_17, R.drawable.avatar_18,
)

private data class BadgeDefinition(val title: String, val description: String, val icon: String)

private val fallbackBadges = listOf(
    BadgeDefinition("校园寻猫员", "首发并确认了校园新猫", "pin"),
    BadgeDefinition("猫名题签", "为新猫定下图鉴名字", "book"),
    BadgeDefinition("花纹见证人", "参与了形成身份结论的辨认投票", "focus"),
)

internal fun profileBadges(data: JSONObject): List<JSONObject> {
    if (data.has("badge_catalog")) return data.items("badge_catalog")
    val earned = data.items("badges").associateBy { it.text("title") }
    return fallbackBadges.map { badge ->
        val count = earned[badge.title]?.optInt("count") ?: 0
        jsonOf("title" to badge.title, "description" to badge.description, "icon" to badge.icon,
            "count" to count, "unlocked" to (count > 0))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfileOverview(
    vm: CampusViewModel,
    user: JSONObject,
    data: JSONObject,
    profile: JSONObject?,
    badges: List<JSONObject>,
    sightingCount: Int,
    action: ScreenAction,
    notice: (String) -> Unit,
) {
    val context = LocalContext.current
    val earned = badges.filter { it.optBoolean("unlocked") }
    val nickname = user.text("nickname")
    val bio = profile?.text("bio").orEmpty()
    val shareToken = profile?.text("share_token").orEmpty()
    var editingAvatar by rememberSaveable(vm.identity) { mutableStateOf(false) }
    var editingBio by rememberSaveable(vm.identity) { mutableStateOf(false) }
    var confirmSharing by rememberSaveable(vm.identity) { mutableStateOf(false) }
    var nextBio by rememberSaveable(vm.identity, bio) { mutableStateOf(bio) }

    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.Top) {
        ProfileAvatar(vm, profile, Modifier.size(72.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(nickname, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            if (bio.isNotBlank()) Text(bio, style = MaterialTheme.typography.bodyMedium)
            if (earned.isNotEmpty()) FlowRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) { earned.forEach { BadgeIcon(it, Modifier.size(32.dp), showLabel = true) } }
        }
    }
    if (profile != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(enabled = !action.busy, onClick = { editingAvatar = true }) { Text("更换头像") }
        TextButton(enabled = !action.busy, onClick = { nextBio = bio; editingBio = true }) { Text("编辑简介") }
    }

    val stats = data.optJSONObject("profile_stats")
    HorizontalDivider()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ProfileStat("目击", (stats?.optInt("sightings", sightingCount) ?: sightingCount).toString(), Modifier.weight(1f))
        val reunionCount = data.items("reunions").size
        ProfileStat("重遇", (stats?.optInt("reunions", reunionCount) ?: reunionCount).toString(), Modifier.weight(1f))
        ProfileStat("徽章", "${earned.size}/${badges.size}", Modifier.weight(1f))
    }
    HorizontalDivider()

    if (profile != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !action.busy, onClick = {
            if (shareToken.isBlank()) confirmSharing = true
            else action.run {
                vm.api.json("/me/profile", jsonOf("share" to false))
                vm.refresh()
                notice("主页分享已关闭。")
            }
        }) { Text(if (shareToken.isBlank()) "开启主页分享" else "关闭分享") }
        if (shareToken.isNotBlank()) TextButton(onClick = {
            val link = vm.api.origin.newBuilder().fragment("profile/$shareToken").build().toString()
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("琴园有猫个人主页", link))
            if (clipboard != null) notice("已复制主页链接。")
        }) { Text("复制主页链接") }
    }

    if (editingAvatar && profile != null) AvatarEditor(vm, profile, action, notice) { editingAvatar = false }
    if (editingBio) AlertDialog(
        onDismissRequest = { if (!action.busy) editingBio = false },
        title = { Text("编辑简介") },
        text = { Entry("个人简介（最多 80 字）", nextBio, singleLine = false) { nextBio = it.take(80) } },
        confirmButton = {
            TextButton(enabled = !action.busy, onClick = { action.run {
                vm.api.json("/me/profile", jsonOf("bio" to nextBio.trim()))
                editingBio = false
                vm.refresh()
            } }) { Text("保存") }
        },
        dismissButton = { TextButton(enabled = !action.busy, onClick = { editingBio = false }) { Text("取消") } },
    )
    if (confirmSharing) AlertDialog(
        onDismissRequest = { if (!action.busy) confirmSharing = false },
        title = { Text("开启主页分享？") },
        text = { Text("拿到链接并已登录的同学可查看你的昵称、头像、简介和已点亮的徽章。") },
        confirmButton = {
            TextButton(enabled = !action.busy, onClick = { action.run {
                vm.api.json("/me/profile", jsonOf("share" to true))
                confirmSharing = false
                vm.refresh()
            } }) { Text("开启分享") }
        },
        dismissButton = { TextButton(enabled = !action.busy, onClick = { confirmSharing = false }) { Text("取消") } },
    )
}

@Composable
private fun ProfileStat(label: String, value: String, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(value, color = Forest, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ProfileAvatar(vm: CampusViewModel, profile: JSONObject?, modifier: Modifier) {
    val path = profile?.text("avatar_url").orEmpty()
    val resource = presets.getOrNull(presetIndex(profile?.text("avatar_preset").orEmpty()))
    val api = vm.api
    val photo by produceState<Bitmap?>(null, api, vm.identity, vm.revision, path) {
        if (path.isNotBlank()) value = api.avatar(path)
    }
    Box(modifier.clip(CircleShape).background(Sand), contentAlignment = Alignment.Center) {
        val bitmap = photo
        when {
            bitmap != null -> Image(bitmap.asImageBitmap(), "我的头像", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            resource != null -> Image(painterResource(resource), "我的头像", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else -> Icon(Icons.Outlined.PersonOutline, "默认头像", Modifier.size(34.dp), tint = Forest)
        }
    }
}

@Composable
internal fun ProfileBadgeWall(badges: List<JSONObject>) {
    Heading("我的徽章")
    badges.forEach { badge ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            BadgeIcon(badge, Modifier.size(44.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(badge.text("title"), fontWeight = FontWeight.SemiBold)
                Text(badge.text("description"), style = MaterialTheme.typography.bodySmall)
                Text(if (badge.optBoolean("unlocked")) "已点亮 · ${badge.optInt("count")} 次" else "未点亮",
                    color = if (badge.optBoolean("unlocked")) Forest else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun BadgeIcon(badge: JSONObject, modifier: Modifier, showLabel: Boolean = false) {
    val (symbol, color, background) = when (badge.text("icon")) {
        "pin" -> Triple(Icons.Outlined.Place, Color(0xFF2B6444), Color(0xFFDDEBDC))
        "book" -> Triple(Icons.AutoMirrored.Outlined.MenuBook, Color(0xFF854424), Color(0xFFF5E2D3))
        else -> Triple(Icons.Outlined.CenterFocusStrong, Color(0xFF345781), Color(0xFFDFEAF7))
    }
    val active = badge.optBoolean("unlocked")
    Box(modifier.clip(CircleShape).background(if (active) background else Color(0xFFE5E5E2)),
        contentAlignment = Alignment.Center) {
        Icon(if (active) symbol else Icons.Outlined.Lock, if (showLabel) badge.text("title") else null,
            Modifier.size(if (showLabel) 18.dp else 23.dp), tint = if (active) color else Color(0xFF676966))
    }
}

private fun presetId(index: Int): String = "avatar-${(index + 1).toString().padStart(2, '0')}"

private fun presetIndex(id: String): Int = presets.indices.firstOrNull { presetId(it) == id } ?: -1

@Composable
private fun AvatarEditor(
    vm: CampusViewModel,
    profile: JSONObject,
    action: ScreenAction,
    notice: (String) -> Unit,
    close: () -> Unit,
) {
    val context = LocalContext.current
    var photo by remember { mutableStateOf<Bitmap?>(null) }
    var selection by remember { mutableStateOf<Int?>(null) }
    var zoom by remember { mutableStateOf(1f) }
    var focusX by remember { mutableStateOf(.5f) }
    var focusY by remember { mutableStateOf(.5f) }
    val current = presetIndex(profile.text("avatar_preset"))
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) action.run {
            val decoded = withContext(Dispatchers.IO) {
                val prepared = preparePhoto(context, uri)
                try {
                    requireNotNull(BitmapFactory.decodeFile(prepared.path)) { "无法读取头像，请重新选图。" }
                } finally {
                    prepared.delete()
                }
            }
            photo = decoded
            selection = null
            zoom = 1f
            focusX = .5f
            focusY = .5f
        }
    }
    AlertDialog(
        onDismissRequest = { if (!action.busy) close() },
        title = { Text("更换头像") },
        text = {
            Column(Modifier.heightIn(max = 450.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(enabled = !action.busy, onClick = {
                    gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }) { Text("从相册选图") }
                val bitmap = photo
                if (bitmap != null) {
                    val image = remember(bitmap) { bitmap.asImageBitmap() }
                    Canvas(Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape)
                        .semantics { contentDescription = "头像裁剪预览" }
                        .pointerInput(bitmap, zoom, action.busy) {
                            if (!action.busy) detectDragGestures { change, drag ->
                                change.consume()
                                val crop = cropSquare(bitmap.width, bitmap.height, zoom, focusX, focusY)
                                val stepX = bitmap.width - crop.side
                                val stepY = bitmap.height - crop.side
                                if (stepX > 0) focusX = (focusX - drag.x * crop.side / (size.width * stepX.toFloat())).coerceIn(0f, 1f)
                                if (stepY > 0) focusY = (focusY - drag.y * crop.side / (size.height * stepY.toFloat())).coerceIn(0f, 1f)
                            }
                        }) {
                        val crop = cropSquare(image.width, image.height, zoom, focusX, focusY)
                        drawImage(image, srcOffset = IntOffset(crop.left, crop.top), srcSize = IntSize(crop.side, crop.side),
                            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
                    }
                    Slider(value = zoom, onValueChange = { zoom = it }, valueRange = 1f..3f,
                        enabled = !action.busy, modifier = Modifier.semantics { contentDescription = "头像缩放" })
                }
                Text("预设头像", fontWeight = FontWeight.SemiBold)
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    presets.indices.chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            row.forEach { index ->
                                val selected = photo == null && index == (selection ?: current)
                                val label = "预设头像 ${index + 1}"
                                Box(Modifier.size(54.dp).clip(RoundedCornerShape(12.dp))
                                    .border(2.dp, if (selected) Forest else Color.Transparent, RoundedCornerShape(12.dp))
                                    .selectable(selected = selected, enabled = !action.busy, role = Role.RadioButton) {
                                        selection = index
                                        photo = null
                                    }.semantics { contentDescription = label }.padding(4.dp)) {
                                    Image(painterResource(presets[index]), null, Modifier.fillMaxSize().clip(CircleShape),
                                        contentScale = ContentScale.Crop)
                                }
                            }
                        }
                    }
                }
                if (current >= 0 || profile.text("avatar_url").isNotBlank()) TextButton(enabled = !action.busy, onClick = {
                    action.run {
                        vm.api.json("/me/avatar", jsonOf("remove" to true))
                        close()
                        vm.refresh()
                        notice("已恢复默认头像。")
                    }
                }) { Text("恢复默认头像") }
            }
        },
        confirmButton = {
            TextButton(enabled = !action.busy && (photo != null || selection != null), onClick = { action.run {
                val bitmap = photo
                val payload = if (bitmap != null) jsonOf("image" to encodeAvatar(bitmap, zoom, focusX, focusY))
                    else jsonOf("preset" to presetId(requireNotNull(selection)))
                vm.api.json("/me/avatar", payload)
                close()
                vm.refresh()
                notice("头像已更新。")
            } }) { Text("保存头像") }
        },
        dismissButton = { TextButton(enabled = !action.busy, onClick = close) { Text("取消") } },
    )
}

private data class CropSquare(val left: Int, val top: Int, val side: Int)

private fun cropSquare(width: Int, height: Int, zoom: Float, focusX: Float, focusY: Float): CropSquare {
    val side = (minOf(width, height) / zoom).roundToInt().coerceAtLeast(1)
    return CropSquare(((width - side) * focusX).roundToInt(), ((height - side) * focusY).roundToInt(), side)
}

private suspend fun encodeAvatar(bitmap: Bitmap, zoom: Float, focusX: Float, focusY: Float): String =
    withContext(Dispatchers.IO) {
        val crop = cropSquare(bitmap.width, bitmap.height, zoom, focusX, focusY)
        val square = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.side, crop.side)
        try {
            val scaled = Bitmap.createScaledBitmap(square, 256, 256, true)
            try {
                val output = ByteArrayOutputStream()
                require(scaled.compress(Bitmap.CompressFormat.JPEG, 84, output)) { "无法保存头像，请重试。" }
                "data:image/jpeg;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
            } finally {
                if (scaled !== square) scaled.recycle()
            }
        } finally {
            if (square !== bitmap) square.recycle()
        }
    }
