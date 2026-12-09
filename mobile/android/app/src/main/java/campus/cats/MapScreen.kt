package campus.cats

import android.Manifest
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.MapsInitializer
import com.amap.api.maps.TextureMapView
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.MyLocationStyle
import com.amap.api.maps.model.TextOptions
import org.json.JSONObject

private val campusCenter = LatLng(41.727829, 123.493886)

private inline fun <T> amapCall(action: () -> T): T? = try {
    action()
} catch (error: Throwable) {
    if (error !is RuntimeException && error !is LinkageError) throw error
    Log.w("CampusMap", "Native map call failed (${error.javaClass.simpleName})")
    null
}

private fun createCampusMap(context: Context): Pair<TextureMapView, AMap>? {
    var view: TextureMapView? = null
    val result = amapCall {
        MapsInitializer.updatePrivacyShow(context.applicationContext, true, true)
        MapsInitializer.updatePrivacyAgree(context.applicationContext, true)
        val created = TextureMapView(context)
        view = created
        created.onCreate(Bundle())
        created to checkNotNull(created.map)
    }
    if (result == null) view?.let { amapCall(it::onDestroy) }
    return result
}

@Composable
internal fun MapScreen(vm: CampusViewModel) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AmapAccess {
            val places by produceState(emptyList<JSONObject>(), vm.api) {
                value = runCatching { vm.api.json("/map/places").items("places") }.getOrDefault(emptyList())
            }
            InteractiveCampusMap(Modifier.weight(1f), places = places, showCurrent = true)
        }
    }
}

@Composable
internal fun ObservationPlace(vm: CampusViewModel, record: JSONObject) {
    val point = PhotoLocation.read(record)
    Text(record.text("area").ifBlank { "地点待补充" })
    if (point != null) {
        Text(point.summary())
        AmapAccess {
            val places by produceState(emptyList<JSONObject>(), vm.api) {
                value = runCatching { vm.api.json("/map/places").items("places") }.getOrDefault(emptyList())
            }
            InteractiveCampusMap(Modifier.height(345.dp), point, places)
        }
    }
}

@Composable
internal fun SightingScreen(vm: CampusViewModel, nav: NavHostController, catId: Long, sightingId: Long) {
    DataPage(vm, "/cats/$catId") { data ->
        val sighting = data.items("sightings").firstOrNull {
            it.optLong("id") == sightingId && it.text("status") == "confirmed"
        }
        Page {
            if (sighting == null) Text("这条目击已撤回或暂不可用。")
            else {
                Heading(data.optJSONObject("cat")?.text("name").orEmpty(), campusTime(sighting.text("observed_at")))
                CampusPhoto(
                    vm,
                    sighting.text("photo_url"),
                    "目击照片",
                    Modifier.height(220.dp).clip(RoundedCornerShape(18.dp)),
                )
                ObservationPlace(vm, sighting)
                if (sighting.text("note").isNotBlank()) Text(sighting.text("note"))
                TextButton(onClick = { nav.popBackStack() }) { Text("回到猫咪档案") }
            }
        }
    }
}

@Composable
internal fun LocationPicker(initial: PhotoLocation?, dismiss: () -> Unit, selected: (PhotoLocation) -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("选择目击位置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AmapAccess {
                    Text("拖动地图，把目击位置对准中心。")
                    InteractiveCampusMap(Modifier.height(320.dp), initial, pick = selected)
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("取消") } }
    )
}

@Composable
private fun AmapAccess(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { context.mapPrivacy() }
    var consent by remember(prefs) { mutableStateOf(prefs.getBoolean(MAP_CONSENT, false)) }
    var ask by rememberSaveable { mutableStateOf(false) }
    when {
        !BuildConfig.HAS_AMAP_KEY -> Text("此安装包未启用高德地图。")
        !supportsAmapNativeLibraries() -> Text("此设备无法加载原生高德地图。")
        consent -> content()
        else -> Button(onClick = { ask = true }) { Text("启用高德地图") }
    }
    if (ask) AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text("启用高德地图") },
        text = { Text(MAP_PRIVACY_TEXT) },
        confirmButton = {
            TextButton(onClick = {
                prefs.edit().putBoolean(MAP_CONSENT, true).apply()
                consent = true
                ask = false
            }) { Text("同意并启用") }
        },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("取消") } }
    )
}

@Composable
private fun InteractiveCampusMap(
    modifier: Modifier,
    point: PhotoLocation? = null,
    places: List<JSONObject> = emptyList(),
    showCurrent: Boolean = false,
    pick: ((PhotoLocation) -> Unit)? = null,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val cameraPoint = remember(point, context) { amapCall { point?.mapPoint(context) ?: campusCenter } }
    val campusMap = remember(context, cameraPoint != null) { cameraPoint?.let { createCampusMap(context) } }
    var mapFailed by remember(campusMap) { mutableStateOf(false) }
    if (cameraPoint == null || campusMap == null || mapFailed) {
        val message = if (pick == null) "原生高德地图暂不可用。" else "地图暂不可用，可以返回填写地点。"
        Text(message, modifier)
        return
    }
    val (view, map) = campusMap
    fun updateMap(action: () -> Unit) {
        if (!mapFailed && amapCall(action) == null) mapFailed = true
    }
    val zoom = if (point != null || pick != null) 18f else 16f
    LaunchedEffect(view, cameraPoint, pick != null) {
        updateMap {
            map.clear()
            map.uiSettings.isZoomControlsEnabled = true
            map.uiSettings.isScaleControlsEnabled = true
            map.uiSettings.isMyLocationButtonEnabled = false
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(cameraPoint, zoom))
            if (point != null && pick == null) map.addMarker(MarkerOptions().position(cameraPoint).title("目击位置"))
        }
    }
    LaunchedEffect(view, places, point, showCurrent) {
        if ((point == null && !showCurrent) || pick != null) return@LaunchedEffect
        updateMap {
            places.forEach { place ->
                val label = PhotoLocation.read(place)?.copy(crs = "GCJ02") ?: return@forEach
                val inNeighborhood = showCurrent || (
                    kotlin.math.abs(label.latitude - cameraPoint.latitude) < .002 &&
                        kotlin.math.abs(label.longitude - cameraPoint.longitude) < .0025
                    )
                if (inNeighborhood) {
                    val name = place.text("name") + if (place.optBoolean("estimated")) "（参考）" else ""
                    map.addText(
                        TextOptions().position(label.mapPoint(context)).text(name)
                            .fontSize(23).fontColor(Color.rgb(26, 57, 43))
                            .backgroundColor(Color.argb(225, 255, 255, 255))
                    )
                }
            }
        }
    }
    var permitted by remember { mutableStateOf(context.permitted(Manifest.permission.ACCESS_FINE_LOCATION)) }
    var locating by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permitted = context.permitted(Manifest.permission.ACCESS_FINE_LOCATION)
        if (permitted) locating = true else message = "开启精确位置权限后可定位。"
    }
    DisposableEffect(view, owner) {
        var isResumed = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    permitted = context.permitted(Manifest.permission.ACCESS_FINE_LOCATION)
                    isResumed = true
                    updateMap(view::onResume)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    if (isResumed) {
                        isResumed = false
                        updateMap(view::onPause)
                    }
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            amapCall {
                map.isMyLocationEnabled = false
                map.clear()
            }
            if (isResumed) amapCall(view::onPause)
            (view.parent as? ViewGroup)?.removeView(view)
            amapCall(view::onDestroy)
        }
    }
    LaunchedEffect(view, permitted, showCurrent) {
        if (showCurrent) {
            updateMap {
                map.setMyLocationStyle(MyLocationStyle().myLocationType(MyLocationStyle.LOCATION_TYPE_LOCATION_ROTATE_NO_CENTER))
                map.isMyLocationEnabled = permitted
            }
        }
    }
    LaunchedEffect(view, locating) {
        if (locating) {
            val fix = freshFix(context)
            if (fix == null) message = "暂时无法取得精确位置。"
            else {
                message = ""
                updateMap { map.animateCamera(CameraUpdateFactory.newLatLngZoom(fix.mapPoint(context), 18f)) }
            }
            locating = false
        }
    }
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))) {
        AndroidView(
            factory = {
                object : FrameLayout(it) {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
                            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> parent?.requestDisallowInterceptTouchEvent(false)
                        }
                        return super.dispatchTouchEvent(event)
                    }
                }.apply {
                    (view.parent as? ViewGroup)?.removeView(view)
                    addView(view, FrameLayout.LayoutParams(-1, -1))
                }
            },
            modifier = Modifier.fillMaxSize(),
            onRelease = { container -> container.removeAllViews() },
        )
        if (pick != null) Text("＋", Modifier.align(Alignment.Center), fontSize = 27.sp)
        if (point != null || showCurrent || pick != null) {
            // Keep 60dp bottom clearance so AMap logo + scale bar at bottom-left stay completely unobstructed.
            Row(
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 60.dp, end = 72.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick = {
                    when {
                        pick != null -> {
                            val center = amapCall { map.cameraPosition.target }
                            if (center == null) mapFailed = true
                            else pick(PhotoLocation(center.latitude, center.longitude, "GCJ02", "manual"))
                        }
                        showCurrent -> {
                            message = ""
                            if (permitted) locating = true else permissions.launch(locationPermissions)
                        }
                        else -> updateMap { map.animateCamera(CameraUpdateFactory.newLatLngZoom(cameraPoint, zoom)) }
                    }
                }) {
                    Text(
                        when {
                            pick != null -> "采用中心位置"
                            locating -> "定位中…"
                            showCurrent -> "我的位置"
                            else -> "回到目击点"
                        }
                    )
                }
                if (showCurrent) {
                    FilledTonalButton(onClick = {
                        message = ""
                        updateMap { map.animateCamera(CameraUpdateFactory.newLatLngZoom(campusCenter, 16f)) }
                    }) {
                        Text("回到琴园")
                    }
                }
            }
        }
        if (message.isNotBlank()) {
            Surface(
                modifier = Modifier.align(Alignment.TopCenter).padding(12.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.94f),
                shadowElevation = 3.dp,
            ) {
                Text(
                    message,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
