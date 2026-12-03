package campus.cats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume

@RunWith(AndroidJUnit4::class)
class DraftCompatibilityTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun oldDraftImportRetainsCoordinatesAndRequestAndIsIdempotent() = runBlocking {
        val drafts = Drafts(context)
        val site = "https://${UUID.randomUUID()}.example/"
        val boxes = JSONArray("[[0.15,0.2,0.3,0.4],[0.52,0.17,0.3,0.5]]")
        val input = jsonOf(
            "id" to 42, "photo" to photoUri(), "area" to "南门", "note" to "两只猫",
            "observed_at" to "2026-11-26T10:45:06.001Z", "boxes" to boxes,
            "latitude" to 41.727829, "longitude" to 123.493886, "location_accuracy" to 12.5,
            "request_id" to "prior-upload-id"
        )
        drafts.legacy(site, input)
        drafts.legacy(site, input)
        try {
            val row = drafts.observe(site, 0).first().single()
            assertEquals("prior-upload-id", row.requestId)
            assertEquals("南门", row.area)
            assertEquals("两只猫", row.note)
            assertEquals("2026-11-26T10:45:06.001Z", row.observed)
            assertEquals(41.727829, row.latitude!!, 0.00000001)
            assertEquals(123.493886, row.longitude!!, 0.00000001)
            assertEquals(12.5, row.accuracy!!, 0.00000001)
            assertEquals(readBoxes(boxes), readBoxes(JSONArray(row.boxes)))
            val firstBox = readBoxes(JSONArray(row.boxes)).toJson().getJSONArray(0)
            assertEquals(0.30, firstBox.getDouble(2), 0.00000001)
            assertEquals(0.40, firstBox.getDouble(3), 0.00000001)
            assertTrue(drafts.readPhoto(row).length() > 0)
        } finally {
            drafts.observe(site, 0).first().forEach { drafts.remove(it) }
        }
    }

    @Test
    fun nativeDraftVisibilityAndPublicCacheStayScoped() = runBlocking {
        val drafts = Drafts(context)
        val site = "https://${UUID.randomUUID()}.example/"
        val other = "https://elsewhere.example/"
        val id = UUID.randomUUID().toString()
        val localPhoto = File.createTempFile("room-fixture-", ".jpg", context.cacheDir)
        localPhoto.writeBytes(Base64.decode(photoUri().substringAfter(','), Base64.DEFAULT))
        val row = DraftRecord(
            id, site, 71L, null, "", "南门", "", "2026-11-26T10:45:06Z", "[]",
            null, null, null, "request-once", false
        )
        try {
            drafts.save(row, localPhoto)
            assertEquals(id, drafts.observe(site, 71).first().single().id)
            assertTrue(drafts.observe(site, 72).first().isEmpty())
            assertTrue(drafts.observe(site, 0).first().isEmpty())
            assertTrue(drafts.observe(other, 71).first().isEmpty())

            drafts.cache(site, "/home", jsonOf("community_inbox" to 9, "favorite_ids" to JSONArray(listOf(2)),
                "cats" to JSONArray()))
            val snapshot = requireNotNull(drafts.cached(site, "/home"))
            assertFalse(snapshot.has("community_inbox"))
            assertFalse(snapshot.has("favorite_ids"))
            assertTrue(snapshot.has("cats"))
            assertNull(drafts.cached(other, "/home"))
        } finally {
            localPhoto.delete()
            drafts.observe(site, 71).first().forEach { drafts.remove(it) }
        }
    }

    @Test
    fun legacyBrowserStorageCanBeReadWithoutNetwork() = runBlocking {
        val drafts = Drafts(context)
        val site = "https://${UUID.randomUUID()}.example/"
        val input = jsonOf(
            "id" to 49, "photo" to photoUri(), "area" to "北门",
            "request_id" to "indexeddb-fixture", "observed_at" to "2026-11-26T10:45:06Z"
        )
        withContext(Dispatchers.Main) {
            val oldView = WebView(context)
            try {
                oldView.settings.javaScriptEnabled = true
                oldView.settings.domStorageEnabled = true
                oldView.settings.blockNetworkLoads = true
                oldView.loadDataWithBaseURL(site, """
                    <!doctype html><script>
                    const request = indexedDB.open('campuscats-local-notes', 1);
                    request.onupgradeneeded = () => request.result.createObjectStore('notes', {keyPath:'id', autoIncrement:true});
                    request.onsuccess = () => {
                        const tx = request.result.transaction('notes', 'readwrite');
                        tx.objectStore('notes').put($input);
                        tx.oncomplete = () => window.seeded = true;
                    };
                    </script>
                """.trimIndent(), "text/html", "utf-8", null)
                withTimeout(15_000) {
                    while (!suspendCancellableCoroutine<Boolean> { state ->
                        oldView.evaluateJavascript("!!window.seeded") { state.resume(it == "true") }
                    }) delay(40)
                }
            } finally {
                oldView.destroy()
            }
            assertEquals(1, importLegacyOrigin(context, drafts, site))
        }
        try {
            assertEquals("indexeddb-fixture", drafts.observe(site, 0).first().single().requestId)
        } finally {
            drafts.observe(site, 0).first().forEach { drafts.remove(it) }
        }
    }

    private fun photoUri(): String {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(128, 155, 96))
        val buffer = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, buffer)
        bitmap.recycle()
        return "data:image/jpeg;base64," + Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP)
    }
}
