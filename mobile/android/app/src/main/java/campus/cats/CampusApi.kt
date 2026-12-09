package campus.cats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun originUrl(value: String): HttpUrl {
    val url = value.trim().toHttpUrlOrNull()
    require(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty()
        && url.encodedPath == "/" && url.query == null && url.fragment == null) {
        "请输入 HTTPS 站点地址，例如 https://thickearth.online。"
    }
    return url
}

internal class ApiError(message: String, val status: Int) : IOException(message)

internal class CampusApi(context: Context, val origin: HttpUrl) {
    private val cookies = SiteSession(context, origin)
    internal val transport: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookies)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(95, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun clearSession() = cookies.clear()

    suspend fun json(path: String, body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        val url = resolve("/api" + path)
        val request = Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK)
            .header("Accept", "application/json")
        if (body != null) {
            request.header("Origin", origin.toString().removeSuffix("/"))
            request.post(body.toString().toRequestBody("application/json".toMediaType()))
        }
        transport.newCall(request.build()).execute().use { response ->
            val parsed = response.body?.string()?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (!response.isSuccessful) {
                throw ApiError(parsed?.optString("error")?.takeIf(String::isNotBlank)
                    ?: "服务器暂时不可用，请稍后重试。", response.code)
            }
            parsed ?: throw ApiError("服务器返回了无法读取的数据。", response.code)
        }
    }

    suspend fun image(path: String): Bitmap? {
        if (!Regex("/media/(crop|thumb|frame)/[0-9]+[.]jpg").matches(path)) return null
        return loadImage(path)
    }

    suspend fun avatar(path: String): Bitmap? {
        if (!Regex("/api/me/avatar(?:[?]v=[A-Za-z0-9_-]{1,96})?").matches(path)) return null
        return loadImage(path)
    }

    private suspend fun loadImage(path: String): Bitmap? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(resolve(path)).cacheControl(CacheControl.FORCE_NETWORK).build()
        try {
            transport.newCall(request).execute().use { response ->
                val body = response.body ?: return@use null
                if (!response.isSuccessful || body.contentLength() > 6_000_000) return@use null
                val bytes = body.bytes().takeIf { it.isNotEmpty() && it.size <= 6_000_000 } ?: return@use null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@use null
                var sample = 1
                val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
                while (maxEdge / sample > 1280) sample *= 2
                val decodeOptions = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    if (path.endsWith(".jpg", ignoreCase = true)) {
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
            }
        } catch (_: IOException) {
            null
        }
    }

    fun resolve(path: String): HttpUrl {
        require(path.startsWith("/") && !path.startsWith("//"))
        val resolved = requireNotNull(origin.resolve(path))
        require(resolved.scheme == origin.scheme && resolved.host == origin.host && resolved.port == origin.port)
        return resolved
    }
}

private class SiteSession(context: Context, private val origin: HttpUrl) : CookieJar {
    private val prefs = context.getSharedPreferences("campus_native_sessions", Context.MODE_PRIVATE)
    private val slot = origin.toString()
    private var current: Cookie? = null

    init {
        current = runCatching {
            val encoded = prefs.getString(slot, null) ?: return@runCatching null
            val packed = Base64.decode(encoded, Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
            cipher.updateAAD(slot.toByteArray(Charsets.UTF_8))
            Cookie.parse(origin, cipher.doFinal(packed.copyOfRange(12, packed.size)).toString(Charsets.UTF_8))
                ?.takeIf { it.name == "campus_session" && it.hostOnly && it.domain == origin.host && it.path == "/" }
        }.getOrNull()
    }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (!sameOrigin(url)) return
        val next = cookies.firstOrNull {
            it.name == "campus_session" && it.hostOnly && it.domain == origin.host && it.path == "/"
        } ?: return
        if (next.expiresAt <= System.currentTimeMillis() || next.value.isBlank()) {
            clear()
            return
        }
        current = next
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
            cipher.updateAAD(slot.toByteArray(Charsets.UTF_8))
            val packed = cipher.iv + cipher.doFinal(next.toString().toByteArray(Charsets.UTF_8))
            prefs.edit().putString(slot, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> = current
        ?.takeIf { sameOrigin(url) && it.expiresAt > System.currentTimeMillis() && it.matches(url) }
        ?.let(::listOf) ?: emptyList()

    @Synchronized
    fun clear() {
        current = null
        prefs.edit().remove(slot).apply()
    }

    private fun sameOrigin(url: HttpUrl) = url.isHttps && url.host == origin.host && url.port == origin.port

    companion object {
        @Synchronized
        private fun keystoreKey(): SecretKey {
            val alias = "CampusCatsNativeSession"
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(alias, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
                generateKey()
            }
        }
    }
}

internal fun jsonOf(vararg pairs: Pair<String, Any?>): JSONObject =
    JSONObject().apply { pairs.forEach { (name, value) -> put(name, value ?: JSONObject.NULL) } }

internal fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name)

internal fun JSONObject.items(name: String): List<JSONObject> = optJSONArray(name)?.let { array ->
    (0 until array.length()).mapNotNull(array::optJSONObject)
} ?: emptyList()

internal fun JSONObject.strings(name: String): List<String> = optJSONArray(name)?.let { array ->
    (0 until array.length()).mapNotNull { index -> array.opt(index)?.toString()?.takeUnless { it == "null" } }
} ?: emptyList()

internal fun List<PhotoBox>.toJson(): JSONArray = JSONArray().also { array ->
    forEach { box -> array.put(JSONArray(listOf(box.left, box.top, box.right - box.left, box.bottom - box.top))) }
}
