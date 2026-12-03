package campus.cats

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume

@Composable
internal fun LegacyDraftMigration(drafts: Drafts, oldOrigin: String?, notice: (String) -> Unit) {
    val context = LocalContext.current
    val notify by rememberUpdatedState(notice)
    LaunchedEffect(drafts, oldOrigin) {
        if (BuildConfig.APPLICATION_ID != "campus.cats") return@LaunchedEffect
        val config = context.getSharedPreferences("campus_native_draft_import", Context.MODE_PRIVATE)
        val origins = listOfNotNull(oldOrigin, "https://thickearth.online")
            .mapNotNull { runCatching { originUrl(it).toString() }.getOrNull() }
            .distinct()
        var imported = 0
        for (origin in origins) {
            if (config.getBoolean(origin, false)) continue
            try {
                imported += importLegacyOrigin(context, drafts, origin)
                config.edit().putBoolean(origin, true).commit()
            } catch (error: CancellationException) {
                if (error is kotlinx.coroutines.TimeoutCancellationException) {
                    notify("旧草稿将在下次启动时继续导入。")
                } else throw error
            } catch (_: Exception) {
                notify("旧草稿将在下次启动时继续导入。")
            }
        }
        if (imported > 0) notify("已检查旧版草稿，可在本机草稿中查看。")
    }
}

@SuppressLint("SetJavaScriptEnabled")
internal suspend fun importLegacyOrigin(context: Context, drafts: Drafts, origin: String): Int = withTimeout(45_000) {
    val lookup = WebView(context)
    try {
        lookup.settings.javaScriptEnabled = true
        lookup.settings.domStorageEnabled = true
        lookup.settings.blockNetworkLoads = true
        lookup.settings.allowContentAccess = false
        lookup.settings.allowFileAccess = false
        suspendCancellableCoroutine { ready ->
            lookup.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                    WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

                override fun onPageFinished(view: WebView, url: String) {
                    if (ready.isActive) ready.resume(Unit)
                }
            }
            lookup.loadDataWithBaseURL(origin, "<!doctype html><meta name='referrer' content='no-referrer'>", "text/html", "utf-8", null)
        }
        lookup.eval(IMPORT_SCRIPT)
        var total = lookup.eval("window.readState").toIntOrNull() ?: -1
        while (total == -1) {
            delay(50)
            total = lookup.eval("window.readState").toIntOrNull() ?: -1
        }
        check(total >= 0)
        for (index in 0 until total) {
            lookup.eval("window.readDraft($index)")
            var size = lookup.eval("window.readState").toIntOrNull() ?: -1
            while (size == -1) {
                delay(25)
                size = lookup.eval("window.readState").toIntOrNull() ?: -1
            }
            require(size in 1..9_100_000)
            val source = buildString(size) {
                for (offset in 0 until size step 65_536) {
                    val slice = lookup.eval("window.noteJson.slice($offset,${offset + 65_536})")
                    append(JSONTokener(slice).nextValue() as String)
                }
            }
            drafts.legacy(origin, JSONObject(source))
        }
        total
    } finally {
        lookup.stopLoading()
        lookup.destroy()
    }
}

private suspend fun WebView.eval(script: String): String = suspendCancellableCoroutine { result ->
    evaluateJavascript(script) { serialized -> if (result.isActive) result.resume(serialized.orEmpty()) }
}

private const val IMPORT_SCRIPT = """
(function () {
    window.readState = -1;
    const request = indexedDB.open('campuscats-local-notes', 1);
    request.onupgradeneeded = () => request.result.createObjectStore('notes', {keyPath:'id', autoIncrement:true});
    request.onerror = () => { window.readState = -2; };
    request.onsuccess = () => {
        const db = request.result;
        const keys = db.transaction('notes').objectStore('notes').getAllKeys();
        keys.onerror = () => { window.readState = -2; };
        keys.onsuccess = () => {
            window.readState = keys.result.length;
            window.readDraft = index => {
                window.readState = -1;
                const item = db.transaction('notes').objectStore('notes').get(keys.result[index]);
                item.onerror = () => { window.readState = -2; };
                item.onsuccess = () => {
                    window.noteJson = JSON.stringify(item.result);
                    window.readState = window.noteJson ? window.noteJson.length : -2;
                };
            };
        };
    };
})();
"""
