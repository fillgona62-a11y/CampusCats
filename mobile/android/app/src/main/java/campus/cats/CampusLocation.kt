package campus.cats

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.os.Bundle
import android.location.LocationManager
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.maps.CoordinateConverter
import com.amap.api.maps.model.LatLng
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.Instant
import java.util.Locale

internal val locationPermissions = arrayOf(
    Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION
)

internal fun Context.permitted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

internal fun supportsAmapNativeLibraries(architecture: String = System.getProperty("os.arch").orEmpty()): Boolean =
    when (architecture) {
        "aarch64", "arm64", "arm64-v8a", "arm", "armv7l", "armv8l", "armeabi-v7a" -> true
        else -> false
    }

internal fun Context.mapPrivacy() = getSharedPreferences("campus_map_privacy", Context.MODE_PRIVATE)

internal const val MAP_CONSENT = "consent_v1"
internal const val MAP_PRIVACY_TEXT =
    "高德地图用于显示底图和测量拍摄位置。只在你使用地图或拍照定位时读取位置。你可以在系统设置里调整相机和位置授权。"

@Composable
internal fun CapturePermissionIntro() {
    val context = LocalContext.current
    val settings = remember(context) { context.getSharedPreferences("capture_permissions", Context.MODE_PRIVATE) }
    var open by remember(settings) { mutableStateOf(!settings.getBoolean("explained", false)) }
    var showPrivacy by rememberSaveable { mutableStateOf(false) }
    fun dismiss() {
        open = false
        settings.edit().putBoolean("explained", true).apply()
    }
    val location = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    fun requestLocation() {
        if (!context.permitted(Manifest.permission.ACCESS_FINE_LOCATION)) location.launch(locationPermissions)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { requestLocation() }
    if (open) AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text("开启相机和定位") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("相机用于记录猫咪，精确位置用于判断目击地点。\n\n$MAP_PRIVACY_TEXT")
                TextButton(onClick = { showPrivacy = true }) { Text("查看《隐私与服务说明》") }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                dismiss()
                context.mapPrivacy().edit().putBoolean(MAP_CONSENT, true).apply()
                if (context.permitted(Manifest.permission.CAMERA)) requestLocation()
                else camera.launch(Manifest.permission.CAMERA)
            }) { Text("同意并开启") }
        },
        dismissButton = { TextButton(onClick = ::dismiss) { Text("稍后") } }
    )
    if (showPrivacy) CampusPrivacyDialog { showPrivacy = false }
}

@Composable
internal fun CampusPrivacyDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("隐私与服务说明") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "「琴园有猫」用于记录与辨认沈阳理工大学校园猫档案。我们遵循最小必要原则处理以下信息：",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "1. 相机与相册：仅在你主动点击拍照、从相册选图或更换头像时读取图片。未提交的草稿照片仅保存在本机应用私有目录。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "2. 位置与高德地图 SDK（com.amap.api）：仅在你同意启用地图或拍照定位后初始化高德 SDK，用于展示校园底图、转换 WGS84/GCJ-02 坐标及匹配候选楼栋，不在后台持续追踪位置。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "3. 云端联合识图：默认关闭。仅在你单次主动勾选「同意将本次照片用于云端联合识别」或向猫猫助手发送图片时上传分析；未勾选时仅将猫咪裁图提交校内社区辨认。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "4. 账号安全与权利：登录会话经 Android Keystore 硬件密钥加密保存在本机，禁止系统备份导出；通信全程采用 HTTPS 加密。你可随时在系统设置撤回相机/定位权限，或在「我的 → 注销账号」永久删除账号数据。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("我知道了") } },
    )
}

internal data class PhotoLocation(
    val latitude: Double,
    val longitude: Double,
    val crs: String,
    val source: String,
    val accuracy: Double? = null,
    val measuredAt: Instant? = null,
) {
    fun json() = jsonOf(
        "latitude" to latitude, "longitude" to longitude, "crs" to crs, "source" to source,
        "accuracy_m" to accuracy, "measured_at" to measuredAt?.toString(),
    )

    fun mapPoint(context: Context): LatLng {
        val point = LatLng(latitude, longitude)
        return if (crs == "GCJ02") point
        else CoordinateConverter(context).from(CoordinateConverter.CoordType.GPS).coord(point).convert() ?: point
    }

    fun putUploadFields(context: Context, payload: JSONObject) {
        payload.put("location", json())
        var wgs = LatLng(latitude, longitude)
        if (crs == "GCJ02") {
            val converter = CoordinateConverter(context).from(CoordinateConverter.CoordType.GPS)
            repeat(4) {
                val shifted = converter.coord(wgs).convert() ?: wgs
                wgs = LatLng(wgs.latitude + latitude - shifted.latitude, wgs.longitude + longitude - shifted.longitude)
            }
        }
        payload.put("latitude", wgs.latitude)
        payload.put("longitude", wgs.longitude)
        accuracy?.let { payload.put("location_accuracy", it) }
    }

    fun summary(): String = buildString {
        append(String.format(Locale.ROOT, "%.6f, %.6f · %s", latitude, longitude, crs))
        when (source) {
            "manual" -> append(" · 手动选点")
            "legacy" -> append(" · 历史定位")
            else -> accuracy?.let { append(" · 误差约 ${it.toInt()} 米") }
        }
    }

    fun usableAt(shutter: Instant): Boolean =
        accuracy != null && accuracy <= 20.0 &&
            measuredAt?.let { !it.isAfter(shutter) && !it.isBefore(shutter.minusSeconds(5)) } == true

    companion object {
        fun read(record: JSONObject): PhotoLocation? {
            val data = record.optJSONObject("location") ?: record
            val latitude = data.optDouble("latitude")
            val longitude = data.optDouble("longitude")
            if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
            return PhotoLocation(
                latitude, longitude, data.text("crs").ifBlank { "WGS84" },
                data.text("source").ifBlank { "legacy" },
                data.optDouble("accuracy_m", data.optDouble("location_accuracy")).takeIf { it.isFinite() && it > 0 },
                data.text("measured_at").takeIf(String::isNotBlank)?.let { runCatching { Instant.parse(it) }.getOrNull() },
            )
        }
    }
}

@SuppressLint("MissingPermission")
internal fun foregroundFixes(context: Context) = callbackFlow {
    val app = context.applicationContext
    if (!app.permitted(Manifest.permission.ACCESS_FINE_LOCATION)) {
        close()
        return@callbackFlow
    }
    val networkAllowed = BuildConfig.HAS_AMAP_KEY && supportsAmapNativeLibraries() &&
        app.mapPrivacy().getBoolean(MAP_CONSENT, false)
    var client: AMapLocationClient? = null
    fun releaseClient() {
        runCatching { client?.onDestroy() }
        client = null
    }
    if (networkAllowed) {
        try {
            AMapLocationClient.updatePrivacyShow(app, true, true)
            AMapLocationClient.updatePrivacyAgree(app, true)
            val amapClient = AMapLocationClient(app)
            client = amapClient
            amapClient.setLocationOption(AMapLocationClientOption().apply {
                locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
                interval = 1000L
                isNeedAddress = false
                isLocationCacheEnable = false
                isMockEnable = false
            })
            amapClient.setLocationListener { sample ->
                if (sample != null && sample.errorCode == 0 && !sample.isMock && sample.time > 0 &&
                    sample.latitude in -90.0..90.0 && sample.longitude in -180.0..180.0 &&
                    sample.accuracy.isFinite() && sample.accuracy > 0 && sample.coordType in setOf("GCJ02", "WGS84")) {
                    trySend(PhotoLocation(sample.latitude, sample.longitude, sample.coordType,
                        "amap", sample.accuracy.toDouble(), Instant.ofEpochMilli(sample.time)))
                }
            }
            amapClient.startLocation()
        } catch (_: Exception) {
            releaseClient()
        } catch (_: LinkageError) {
            releaseClient()
        }
    }
    val manager = app.getSystemService(LocationManager::class.java)
    val gps = object : LocationListener {
        override fun onLocationChanged(sample: Location) {
            if (sample.hasAccuracy() && sample.accuracy.isFinite() && sample.accuracy > 0 && sample.time > 0) {
                trySend(PhotoLocation(sample.latitude, sample.longitude, "WGS84",
                    "device", sample.accuracy.toDouble(), Instant.ofEpochMilli(sample.time)))
            }
        }
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Legacy LocationListener callback")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }
    val usingGps = runCatching {
        if (manager == null || !manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) false
        else {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gps, Looper.getMainLooper())
            true
        }
    }.getOrDefault(false)
    if (!usingGps && client == null) close()
    awaitClose {
        releaseClient()
        if (usingGps) manager?.removeUpdates(gps)
    }
}

internal suspend fun freshFix(context: Context): PhotoLocation? = withTimeoutOrNull(12_000) {
    foregroundFixes(context).firstOrNull { it.usableAt(Instant.now()) }
}
