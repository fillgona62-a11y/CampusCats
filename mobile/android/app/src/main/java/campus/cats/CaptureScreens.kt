package campus.cats

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Rect
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import android.os.CancellationSignal
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.roundToInt

private val observationZone = ZoneId.of("Asia/Shanghai")
private val observationFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
private fun dateEntry(value: String): String = observationFormat.withZone(observationZone).format(Instant.parse(value))

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun CaptureScreen(vm: CampusViewModel, nav: NavHostController, draftId: String?, notice: (String) -> Unit) {
    val context = LocalContext.current
    val owner = vm.user?.optLong("id") ?: 0L
    val action = rememberAction(notice)
    val site = vm.api.origin.toString()
    val draftRows by remember(site, owner) { vm.drafts.observe(site, owner) }.collectAsState(initial = null)
    val draft = draftRows?.find { it.id == draftId }
    var initialized by rememberSaveable(draftId, site) { mutableStateOf(false) }
    var filename by rememberSaveable(draftId, site) { mutableStateOf("") }
    var area by rememberSaveable(draftId, site) { mutableStateOf("") }
    var note by rememberSaveable(draftId, site) { mutableStateOf("") }
    var time by rememberSaveable(draftId, site) { mutableStateOf(dateEntry(Instant.now().toString())) }
    var originalTime by rememberSaveable(draftId, site) { mutableStateOf("") }
    var observedField by rememberSaveable(draftId, site) { mutableStateOf("") }
    var encodedBoxes by rememberSaveable(draftId, site) { mutableStateOf("[]") }
    var consent by rememberSaveable(draftId, site) { mutableStateOf(false) }
    var latitude by rememberSaveable(draftId, site) { mutableStateOf<Double?>(null) }
    var longitude by rememberSaveable(draftId, site) { mutableStateOf<Double?>(null) }
    var accuracy by rememberSaveable(draftId, site) { mutableStateOf<Double?>(null) }
    var requestId by rememberSaveable(draftId, site) { mutableStateOf(UUID.randomUUID().toString()) }
    var camera by rememberSaveable { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    var editingBoxes by rememberSaveable(draftId, site) { mutableStateOf(false) }
    var result by remember(vm.api, vm.identity, filename) { mutableStateOf<JSONObject?>(null) }
    var lookupError by remember(vm.api, vm.identity, filename) { mutableStateOf<String?>(null) }
    val cameraView = remember { BringIntoViewRequester() }

    LaunchedEffect(camera) {
        if (camera) cameraView.bringIntoView()
    }

    LaunchedEffect(draft, initialized) {
        if (draft != null && !initialized) {
            filename = vm.drafts.readPhoto(draft).path
            area = draft.area
            note = draft.note
            time = runCatching { dateEntry(draft.observed) }.getOrDefault(time)
            originalTime = draft.observed
            observedField = time
            encodedBoxes = draft.boxes
            consent = draft.cloudPhoto
            latitude = draft.latitude
            longitude = draft.longitude
            accuracy = draft.accuracy
            requestId = draft.requestId
            initialized = true
        }
    }
    val boxes = remember(encodedBoxes) { readBoxes(JSONArray(encodedBoxes)) }
    val photo = remember(filename) { File(filename).takeIf { filename.isNotBlank() && it.isFile } }
    fun change() {
        requestId = UUID.randomUUID().toString()
        result = null
        lookupError = null
    }
    fun replacePhoto(uri: Uri, original: File? = null) {
        action.run {
            try {
                val file = preparePhoto(context, uri)
                val previous = photo
                if (previous?.parentFile == context.cacheDir) previous.delete()
                filename = file.path
                encodedBoxes = "[]"
                camera = false
                editingBoxes = false
                change()
            } finally {
                original?.delete()
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { replacePhoto(it) }
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) camera = true else notice("相机权限未开启，可以从相册选择照片。")
    }
    fun locate() {
        action.run {
            val fix = location(context) ?: throw IllegalArgumentException("暂时无法取得定位，请填写校园区域。")
            latitude = fix.latitude
            longitude = fix.longitude
            accuracy = fix.accuracy.toDouble()
            change()
        }
    }
    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants.values.any { it }) locate()
        else notice("定位权限未开启，仍可以手动填写校园区域。")
    }
    val photoPreview = key(filename) {
        val bitmap by produceState<Bitmap?>(null) {
            value = withContext(Dispatchers.IO) { photo?.let { BitmapFactory.decodeFile(it.path) } }
        }
        bitmap
    }
    val areas by produceState(emptyList<String>(), vm.api) {
        value = runCatching { vm.api.json("/areas").strings("areas") }.getOrDefault(emptyList())
    }

    fun observed(): String {
        if (originalTime.isNotBlank() && time == observedField) return originalTime
        val parsed = runCatching { LocalDateTime.parse(time.trim(), observationFormat).atZone(observationZone).toInstant() }.getOrNull()
        require(parsed != null && parsed <= Instant.now().plusSeconds(60)) { "请输入已发生的目击时间，格式为 年-月-日 时:分。" }
        return parsed.toString()
    }

    fun record(): DraftRecord {
        require(area.trim().length in 1..60) { "请填写校园区域，最多 60 个字符。" }
        require(note.trim().length <= 500) { "备注最多 500 个字符。" }
        return DraftRecord(
            draft?.id ?: requestId, site, owner, draft?.legacyKey,
            draft?.filename.orEmpty(), area.trim(), note.trim(), observed(), encodedBoxes,
            latitude, longitude, accuracy, requestId, consent
        )
    }

    fun openCamera() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            camera = true
        } else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    fun lookup() {
        val source = photo ?: return
        val api = vm.api
        val identity = vm.identity
        val formId = requestId
        action.run {
            lookupError = null
            result = null
            try {
                val response = api.json("/identify", jsonOf(
                    "photo" to photoData(source), "area" to area.trim(),
                    "boxes" to boxes.ifEmpty { listOf(PhotoBox.Full) }.toJson(),
                    "box_mode" to if (boxes.isEmpty()) "auto" else "manual",
                    "cloud_photo" to true, "require_combined" to true
                ))
                if (formId != requestId || vm.api !== api || vm.identity != identity) return@run
                val detected = readBoxes(response.optJSONArray("detected_boxes"))
                if (boxes.isEmpty() && detected.isNotEmpty()) {
                    encodedBoxes = detected.toJson().toString()
                    requestId = UUID.randomUUID().toString()
                }
                result = response
            } catch (error: IOException) {
                lookupError = if (error is ApiError && error.status == 422) {
                    "请重拍并尽量拍清猫咪的脸部或侧身。"
                } else {
                    "联合查图暂时不可用，请稍后重试。"
                }
            }
        }
    }
    if (draftId != null && draftRows == null) {
        Box(Modifier.fillMaxWidth().height(135.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    if (draftId != null && draft == null) {
        Page { Heading("本机草稿找不到了"); TextButton(onClick = { nav.popBackStack() }) { Text("返回") } }
        return
    }
    Page {
        Heading(if (draftId == null) "记录一次目击" else "继续编辑草稿",
            "拍清脸部或侧身花纹，同一张照片里的小猫可以分别框选。")
        InlineActions {
            Button(enabled = !action.busy, onClick = {
                if (camera) camera = false else openCamera()
            }) { Text(if (camera) "关闭相机" else "打开相机") }
            OutlinedButton(enabled = !action.busy, onClick = {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }) { Text("从相册选择") }
        }
        if (camera) Column(Modifier.bringIntoViewRequester(cameraView)) {
            LiveCamera(action.busy, notice) { path -> replacePhoto(Uri.fromFile(path), path) }
        }
        photoPreview?.let { bitmap ->
            PhotoMarkup(bitmap, boxes, Modifier.fillMaxWidth())
            OutlinedButton(enabled = !action.busy, onClick = { editingBoxes = true }) {
                BoxActionLabel("框选猫咪")
            }
        }
        Entry("校园区域", area) { if (!action.busy) { area = it; change() } }
        val areaMatch = areas.filter { it != area && (area.isBlank() || it.contains(area)) }.take(3)
        areaMatch.forEach { name ->
            TextButton(enabled = !action.busy, onClick = { area = name; change() }) { Text(name) }
        }
        Entry("目击时间（北京时间）", time) { if (!action.busy) { time = it; change() } }
        Entry("备注（可选）", note, singleLine = false) { if (!action.busy) { note = it; change() } }
        InlineActions {
            OutlinedButton(enabled = !action.busy, onClick = {
                if (hasLocation(context)) locate()
                else locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }) { Text(if (latitude != null) "更新定位" else "附上当前位置") }
            if (latitude != null) TextButton(enabled = !action.busy, onClick = {
                latitude = null
                longitude = null
                accuracy = null
                change()
            }) { Text("移除定位") }
        }
        Panel {
            InlineActions {
                Checkbox(checked = consent, enabled = !action.busy, onCheckedChange = { consent = it; change() })
                Text("同意将本次照片用于云端联合识别")
            }
            if (!consent) Text("关闭后，提交的猫咪裁图进入社区辨认。")
        }
        if (action.busy) CircularProgressIndicator(modifier = Modifier.size(26.dp))
        InlineActions {
            OutlinedButton(enabled = photo != null && consent && !action.busy, onClick = ::lookup) {
                Text(if (lookupError == null) "联合查图" else "重试查图")
            }
            OutlinedButton(enabled = photo != null && !action.busy, onClick = {
                action.run {
                    vm.drafts.save(record(), requireNotNull(photo))
                    notice("草稿已保存在本机。")
                    if (draftId != null) nav.popBackStack()
                    else nav.open("drafts")
                }
            }) { Text("保存草稿") }
        }
        lookupError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        result?.let { data ->
            val results = data.items("results")
            if (results.isEmpty()) Panel { Text("请重拍并尽量拍清猫咪的脸部或侧身。") }
            results.forEachIndexed { index, item ->
                LookupCard(photoPreview, item, index + 1) { catId -> nav.open("cat/$catId") }
            }
        }
        if (result != null || lookupError != null) {
            InlineActions {
                OutlinedButton(enabled = !action.busy, onClick = ::openCamera) { Text("重拍") }
                OutlinedButton(enabled = !action.busy && photoPreview != null, onClick = { editingBoxes = true }) {
                    BoxActionLabel("重新框选")
                }
            }
        }
        if (vm.user == null) Button(onClick = { nav.open("login") }) { Text("登录后提交目击") }
        else Button(enabled = photo != null && !action.busy, onClick = {
            action.run { record(); confirm = true }
        }) { Text("核对并提交") }
    }
    if (editingBoxes && photoPreview != null) {
        PhotoBoxEditor(photoPreview, encodedBoxes, dismiss = { editingBoxes = false }) { edited ->
            editingBoxes = false
            if (edited != boxes) {
                encodedBoxes = edited.toJson().toString()
                change()
            }
        }
    }
    if (confirm && photo != null && vm.user != null) AlertDialog(
        onDismissRequest = { if (!action.busy) confirm = false },
        title = { Text("提交这次目击？") },
        text = {
            val route = if (consent) "服务器将联合识别，无法自动判断时发起 24 小时投票。" else "猫咪裁图将进入社区辨认 24 小时。"
            Text(area.trim() + " · " + time + "\n" + route)
        },
        confirmButton = {
            TextButton(enabled = !action.busy, onClick = {
                action.run {
                    val payload = record()
                    val submission = jsonOf(
                        "photo" to photoData(photo),
                        "boxes" to boxes.ifEmpty { listOf(PhotoBox.Full) }.toJson(),
                        "area" to payload.area, "note" to payload.note, "observed_at" to payload.observed,
                        "community" to true, "automatic" to true, "cloud_photo" to payload.cloudPhoto,
                        "request_id" to payload.requestId
                    )
                    if (latitude != null && longitude != null && accuracy != null) {
                        submission.put("latitude", latitude)
                        submission.put("longitude", longitude)
                        submission.put("location_accuracy", accuracy)
                    }
                    val response = vm.api.json("/sightings", submission)
                    draft?.let { vm.drafts.remove(it) }
                    if (photo.parentFile == context.cacheDir) photo.delete()
                    filename = ""
                    encodedBoxes = "[]"
                    consent = false
                    confirm = false
                    change()
                    vm.refresh()
                    notice("目击已提交。")
                    val frame = response.items("sightings").firstOrNull()?.optLong("frame_id") ?: 0L
                    if (frame > 0) nav.open("receipt/$frame")
                }
            }) { Text(if (action.busy) "提交中…" else "确认提交") }
        },
        dismissButton = {
            TextButton(enabled = !action.busy, onClick = { confirm = false }) { Text("继续编辑") }
        }
    )
}

@Composable
private fun BoxActionLabel(label: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.CropFree, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(label)
    }
}

@Composable
private fun PhotoBoxEditor(
    bitmap: Bitmap,
    original: String,
    dismiss: () -> Unit,
    onDone: (List<PhotoBox>) -> Unit
) {
    var draftBoxes by rememberSaveable(original) { mutableStateOf(original) }
    val boxes = remember(draftBoxes) { readBoxes(JSONArray(draftBoxes)) }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier.fillMaxWidth().fillMaxHeight().padding(12.dp),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("框选猫咪", style = MaterialTheme.typography.titleLarge)
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val ratio = bitmap.width.toFloat() / bitmap.height
                    val previewWidth = minOf(maxWidth, maxHeight * ratio)
                    PhotoMarkup(bitmap, boxes, Modifier.width(previewWidth)) { box ->
                        if (boxes.size < 8) draftBoxes = (boxes + box).toJson().toString()
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        enabled = boxes.isNotEmpty(),
                        onClick = { draftBoxes = boxes.dropLast(1).toJson().toString() }
                    ) { Icon(Icons.AutoMirrored.Outlined.Undo, "撤销最后一个框选") }
                    Text("${boxes.size}/8", modifier = Modifier.weight(1f))
                    TextButton(onClick = dismiss) { Text("取消") }
                    Button(onClick = { onDone(boxes) }) { Text("完成") }
                }
            }
        }
    }
}

@Composable
private fun PhotoMarkup(
    bitmap: Bitmap,
    boxes: List<PhotoBox>,
    modifier: Modifier,
    onAdd: ((PhotoBox) -> Unit)? = null
) {
    var start by remember(bitmap) { mutableStateOf<Offset?>(null) }
    var end by remember(bitmap) { mutableStateOf<Offset?>(null) }
    val latestAdd by androidx.compose.runtime.rememberUpdatedState(onAdd)
    val drawing = if (onAdd == null) Modifier else Modifier.pointerInput(bitmap) {
        fun normalized(point: Offset) = Offset(
            (point.x / size.width).coerceIn(0f, 1f), (point.y / size.height).coerceIn(0f, 1f)
        )
        detectDragGestures(
            onDragStart = { point -> start = normalized(point); end = start },
            onDragCancel = { start = null; end = null },
            onDragEnd = {
                makeBox(start, end)?.takeIf { it.right - it.left >= .015 && it.bottom - it.top >= .015 }
                    ?.let { latestAdd?.invoke(it) }
                start = null
                end = null
            }
        ) { change, _ -> end = normalized(change.position); change.consume() }
    }
    BoxWithConstraints(
        modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height).clip(RoundedCornerShape(18.dp)).then(drawing)
    ) {
        val description = if (onAdd == null) "目击照片，已框选 ${boxes.size} 只" else "拖动框出猫咪的位置"
        Image(bitmap.asImageBitmap(), description, Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
        Canvas(Modifier.matchParentSize()) {
            val markings = boxes + listOfNotNull(makeBox(start, end))
            markings.forEach { box ->
                val upper = Offset((box.left * size.width).toFloat(), (box.top * size.height).toFloat())
                val rect = Size(((box.right - box.left) * size.width).toFloat(), ((box.bottom - box.top) * size.height).toFloat())
                drawRect(Color(0x99253B30), upper, rect, style = Stroke(width = 5.dp.toPx()))
                drawRect(Color(0xFFF9FFF9), upper, rect, style = Stroke(width = 2.dp.toPx()))
            }
        }
        val badge = minOf(26.dp, maxWidth, maxHeight)
        val availableX = maxWidth - badge
        val availableY = maxHeight - badge
        val density = LocalDensity.current
        boxes.forEachIndexed { index, box ->
            Box(
                Modifier.offset {
                    with(density) {
                        IntOffset(
                            minOf(availableX, maxWidth * box.left.toFloat()).roundToPx(),
                            minOf(availableY, maxHeight * box.top.toFloat()).roundToPx()
                        )
                    }
                }.size(badge)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    (index + 1).toString(),
                    color = MaterialTheme.colorScheme.onPrimary,
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
    }
}

@Composable
private fun LookupCard(bitmap: Bitmap?, item: JSONObject, number: Int, openCat: (Long) -> Unit) {
    var expanded by remember(item) { mutableStateOf(false) }
    val box = readBoxes(JSONArray().put(item.optJSONArray("box"))).firstOrNull()
    val thumbnail = remember(bitmap, box) {
        if (bitmap != null && box != null) cropThumbnail(bitmap, box).asImageBitmap() else null
    }
    val estimate = item.optJSONObject("identity_estimate")
    val choices = estimate?.items("choices").orEmpty()
    val chosen = choices.firstOrNull { it.text("key") == estimate?.text("choice") }
    val primary = chosen ?: choices.firstOrNull()
    val alternatives = choices.filter { it !== primary }
    val candidates = item.items("candidates").associateBy { it.optLong("id") }
    val matched = chosen?.text("key")?.toLongOrNull()?.let(candidates::get)
    val profile = item.optJSONObject("ai_profile")
    val rejected = item.optBoolean("not_cat")
    val scoreLabel = if (estimate?.optBoolean("calibrated") == true) "匹配评分" else "参考评分"
    val decision = when {
        rejected -> "请重拍，拍清脸部或侧身花纹"
        estimate?.text("decision") == "existing" -> "预计归入「${chosen?.text("name") ?: matched?.text("name") ?: "已有档案"}」"
        estimate?.text("decision") == "new" -> "预计建立新档案"
        else -> "提交后进入社区辨认"
    }

    Panel {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (thumbnail != null) {
                Image(
                    thumbnail, "第 $number 只的裁图", Modifier.size(80.dp).clip(RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Fit
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("第 $number 只", style = MaterialTheme.typography.titleMedium)
                Text(decision)
            }
        }
        if (!rejected) {
            primary?.let {
                val score = identityScore(it.optDouble("weight"))
                if (score != null) Text("$scoreLabel · ${it.text("name")} $score")
            }
            profile?.text("coat")?.takeIf { it.isNotBlank() }?.let { Text("花色 · $it") }
            val breed = profile?.text("breed")?.takeUnless { it.isBlank() || it in listOf("未知", "待确认", "unknown") }
            Text(if (breed == null) "品种待确认" else "模型推测品种 · $breed")
            val certified = matched?.takeIf { it.text("breed_status") == "verified" }?.text("breed")
            if (!certified.isNullOrBlank()) Text("档案已认证品种 · $certified")

            if (matched != null) {
                TextButton(onClick = { openCat(matched.optLong("id")) }) { Text("查看猫咪档案") }
            }
            if (alternatives.isNotEmpty()) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "收起辨认依据" else "查看其他可能")
                }
                if (expanded) alternatives.forEach { candidate ->
                    val label = candidate.text("name")
                    val score = identityScore(candidate.optDouble("weight"))
                    val id = candidate.text("key").toLongOrNull()
                    val text = if (score == null) label else "$label · $score"
                    if (id != null && candidates.containsKey(id)) {
                        TextButton(onClick = { openCat(id) }) { Text(text) }
                    } else Text(text)
                }
            }
        }
    }
}

private fun cropThumbnail(bitmap: Bitmap, box: PhotoBox): Bitmap {
    val left = (box.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
    val top = (box.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
    val right = ceil(box.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
    val bottom = ceil(box.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)
    val scale = minOf(1.0, 240.0 / maxOf(right - left, bottom - top))
    val width = ((right - left) * scale).roundToInt().coerceAtLeast(1)
    val height = ((bottom - top) * scale).roundToInt().coerceAtLeast(1)
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
        android.graphics.Canvas(it).drawBitmap(
            bitmap, Rect(left, top, right, bottom), Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG)
        )
    }
}

internal fun identityScore(weight: Double): String? {
    if (weight !in 0.0..1.0) return null
    val percent = BigDecimal.valueOf(weight).setScale(12, RoundingMode.HALF_EVEN).movePointRight(2)
    val displayed = percent.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros()
    val threshold = BigDecimal.valueOf(60)
    if (displayed.compareTo(threshold) == 0) {
        if (percent > threshold) return "略高于 60%"
        if (percent < threshold) return "略低于 60%"
    }
    return "${displayed.toPlainString()}%"
}

private fun makeBox(start: Offset?, end: Offset?): PhotoBox? = if (start == null || end == null) null else
    PhotoBox(minOf(start.x, end.x).toDouble(), minOf(start.y, end.y).toDouble(),
        maxOf(start.x, end.x).toDouble(), maxOf(start.y, end.y).toDouble())

@Composable
private fun LiveCamera(blocked: Boolean, notice: (String) -> Unit, delivered: (File) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    var capture by remember { mutableStateOf<ImageCapture?>(null) }
    var taking by remember { mutableStateOf(false) }
    var disposed by remember { mutableStateOf(false) }
    DisposableEffect(owner) {
        disposed = false
        val future = ProcessCameraProvider.getInstance(context)
        val executor = ContextCompat.getMainExecutor(context)
        var provider: ProcessCameraProvider? = null
        var preview: Preview? = null
        future.addListener({
            if (!disposed) {
                try {
                    provider = future.get()
                    preview = Preview.Builder().build().apply { surfaceProvider = previewView.surfaceProvider }
                    val shot = ImageCapture.Builder().build()
                    provider?.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, shot)
                    capture = shot
                } catch (_: Exception) {
                    notice("无法打开相机。可以从相册选择照片。")
                }
            }
        }, executor)
        onDispose {
            disposed = true
            val useCases = listOfNotNull(preview, capture).toTypedArray()
            if (useCases.isNotEmpty()) provider?.unbind(*useCases)
        }
    }
    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxWidth().height(256.dp).clip(RoundedCornerShape(18.dp)))
    Button(enabled = capture != null && !taking && !blocked, onClick = {
        val camera = capture ?: return@Button
        taking = true
        val file = File.createTempFile("camera-", ".jpg", context.cacheDir)
        previewView.display?.let { camera.targetRotation = it.rotation }
        camera.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    taking = false
                    if (disposed) file.delete() else delivered(file)
                }
                override fun onError(exception: ImageCaptureException) {
                    taking = false
                    file.delete()
                    if (!disposed) notice("拍摄失败，请重试。")
                }
            })
    }) { Text(if (taking) "拍摄中…" else "拍照") }
}

private fun hasLocation(context: Context) =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

private suspend fun location(context: Context): Location? = kotlinx.coroutines.withTimeoutOrNull(12_000) {
    suspendCancellableCoroutine { continuation ->
        if (!hasLocation(context)) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        val manager = context.getSystemService(LocationManager::class.java)
        val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { it in manager.allProviders && manager.isProviderEnabled(it) }
        if (provider == null) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        try {
            LocationManagerCompat.getCurrentLocation(manager, provider, signal,
                ContextCompat.getMainExecutor(context)) { fix -> if (continuation.isActive) continuation.resume(fix) }
        } catch (_: SecurityException) {
            if (continuation.isActive) continuation.resume(null)
        }
    }
}

@Composable
internal fun DraftsScreen(vm: CampusViewModel, nav: NavHostController, notice: (String) -> Unit) {
    val owner = vm.user?.optLong("id") ?: 0L
    val site = vm.api.origin.toString()
    val list by remember(site, owner) { vm.drafts.observe(site, owner) }.collectAsState(initial = emptyList())
    val action = rememberAction(notice)
    var deleting by remember { mutableStateOf<DraftRecord?>(null) }
    Page {
        Heading("本机草稿", "登录后可从草稿继续提交。")
        if (list.isEmpty()) Text("还没有本机草稿。")
        list.forEach { draft ->
            Panel {
                Heading(draft.area, campusTime(draft.observed))
                if (draft.note.isNotBlank()) Text(draft.note)
                InlineActions {
                    Button(onClick = { nav.open("draft/" + draft.id) }) { Text("继续编辑") }
                    TextButton(enabled = !action.busy, onClick = { deleting = draft }) { Text("删除") }
                }
            }
        }
    }
    val current = deleting
    if (current != null) AlertDialog(
        onDismissRequest = { deleting = null },
        title = { Text("删除这份本机草稿？") },
        confirmButton = { TextButton(onClick = { action.run { vm.drafts.remove(current); deleting = null } }) { Text("删除") } },
        dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } }
    )
}
