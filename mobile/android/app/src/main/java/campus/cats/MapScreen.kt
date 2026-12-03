package campus.cats

import android.os.Bundle
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.CoordinateConverter
import com.amap.api.maps.MapsInitializer
import com.amap.api.maps.TextureMapView
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.MarkerOptions
import org.json.JSONObject

@Composable
internal fun MapScreen(vm: CampusViewModel, nav: NavHostController) {
    val context = LocalContext.current
    val preferences = remember { context.getSharedPreferences("campus_map_privacy", 0) }
    var consent by remember { mutableStateOf(preferences.getBoolean("consent_v1", false)) }
    var asking by rememberSaveable { mutableStateOf(false) }
    DataPage(vm, "/map/sightings") { data ->
        Page {
            Heading("校园足迹", "查看已记录的猫咪足迹和所属校园区域。")
            val pins = data.items("sightings")
            if (BuildConfig.HAS_AMAP_KEY && consent) {
                CampusMap(pins) { id -> if (id > 0) nav.open("cat/$id") }
            } else if (BuildConfig.HAS_AMAP_KEY) {
                Button(onClick = { asking = true }) { Text("启用高德底图") }
            } else Panel { Text("此测试包未配置高德 Android Key，可查看下方足迹列表。") }
            if (pins.isEmpty()) Text("暂时没有附带定位的记录。")
            pins.forEach { pin ->
                Panel {
                    Heading(pin.text("cat_name").ifBlank { "待确认的目击" }, pin.text("area"))
                    Text(campusTime(pin.text("observed_at")))
                    val id = pin.optLong("cat_id")
                    if (id > 0) TextButton(onClick = { nav.open("cat/$id") }) { Text("查看猫咪档案") }
                }
            }
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("启用高德地图") },
        text = { Text("地图底图由高德地图 Android SDK 提供。启用后，SDK 会联网加载底图。") },
        confirmButton = {
            TextButton(onClick = {
                preferences.edit().putBoolean("consent_v1", true).apply()
                consent = true
                asking = false
            }) { Text("同意并启用") }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text("取消") } }
    )
}

@Composable
private fun CampusMap(pins: List<JSONObject>, openCat: (Long) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val mapView = remember {
        MapsInitializer.updatePrivacyShow(context.applicationContext, true, true)
        MapsInitializer.updatePrivacyAgree(context.applicationContext, true)
        TextureMapView(context).apply { onCreate(Bundle()) }
    }
    DisposableEffect(mapView, owner) {
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onResume()
        val watcher = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(watcher)
        onDispose {
            owner.lifecycle.removeObserver(watcher)
            if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onPause()
            mapView.onDestroy()
        }
    }
    val onCat by androidx.compose.runtime.rememberUpdatedState(openCat)
    androidx.compose.runtime.LaunchedEffect(mapView, pins) {
        val map = mapView.map
        map.clear()
        val converter = CoordinateConverter(context).from(CoordinateConverter.CoordType.GPS)
        pins.forEach { pin ->
            val latitude = pin.optDouble("latitude")
            val longitude = pin.optDouble("longitude")
            if (latitude in -90.0..90.0 && longitude in -180.0..180.0) {
                val point = converter.coord(LatLng(latitude, longitude)).convert()
                map.addMarker(MarkerOptions().position(point)
                    .title(pin.text("cat_name").ifBlank { "待确认的目击" })
                    .snippet(pin.text("area"))).setObject(pin.optLong("cat_id"))
            }
        }
        map.setOnInfoWindowClickListener { marker -> (marker.getObject() as? Long)?.let(onCat) }
        map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(41.727829, 123.493886), 16f))
    }
    AndroidView(factory = { mapView }, modifier = Modifier.fillMaxWidth().height(335.dp)
        .clip(androidx.compose.foundation.shape.RoundedCornerShape(20.dp)))
}
