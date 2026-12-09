package campus.cats

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

private const val RELEASE_PACKAGE = "campus.cats"
private const val RELEASE_SIGNER = "f6d95dbdc18be883f2ba2f8f71c0112ddaa57ac552088ba795460195cce9288e"
private const val MAX_APK = 250L * 1024 * 1024
private val digestPattern = Regex("[0-9a-f]{64}")

@Composable
internal fun UpdatesScreen(vm: CampusViewModel, notice: (String) -> Unit) {
    val context = LocalContext.current
    val action = rememberAction(notice)
    if (!vm.isOfficialSite) {
        Page {
            Text("当前版本 ${BuildConfig.VERSION_NAME}", color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant)
            Panel {
                Text("当前连接的是自定义校园服务器（${vm.api.origin.host}）。为保障安装包来源安全，应用内更新仅在连接官方服务器时可用。")
            }
        }
        return
    }
    DataPage(vm, "/app/version") { latest ->
        val incoming = latest.optLong("version_code")
        val current = BuildConfig.VERSION_CODE
        Page {
            Text("当前版本 ${BuildConfig.VERSION_NAME}", color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant)
            Panel {
                if (incoming <= current) {
                    Text("当前已是最新版本。")
                } else {
                    Text("可更新至 " + latest.text("version_name"))
                    if (BuildConfig.APPLICATION_ID != RELEASE_PACKAGE) {
                        Text("当前为独立调试包。")
                    } else Button(enabled = !action.busy, onClick = {
                        action.run {
                            if (!context.packageManager.canRequestPackageInstalls()) {
                                context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                                    data = Uri.parse("package:" + context.packageName)
                                })
                                notice("允许安装后，请返回并再次点下载。")
                            } else {
                                val apk = downloadUpdate(context, vm.api, latest)
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
                                context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, "application/vnd.android.package-archive")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                })
                            }
                        }
                    }) { Text(if (action.busy) "正在下载并校验…" else "下载并安装") }
                }
            }
        }
    }
}

private suspend fun downloadUpdate(context: Context, api: CampusApi, latest: JSONObject): File = withContext(Dispatchers.IO) {
    val installed = context.packageManager.getPackageInfo(context.packageName, signatureFlag())
    val signer = latest.text("signer_sha256")
    val version = latest.optLong("version_code")
    val url = api.resolve(latest.text("apk_url"))
    val hash = url.queryParameter("sha256")
    require(installed.packageName == RELEASE_PACKAGE && signatures(installed) == setOf(RELEASE_SIGNER)
        && signer == RELEASE_SIGNER && version > versionOf(installed)
        && url.encodedPath == "/downloads/CampusCats-Android.apk" && hash != null && digestPattern.matches(hash)) {
        "更新来源或签名信息不一致。"
    }
    val parent = File(context.cacheDir, "updates").apply { mkdirs() }
    val candidate = File.createTempFile("incoming-", ".apk", parent)
    try {
        val request = Request.Builder().url(url).build()
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        api.transport.newCall(request).execute().use { response ->
            val body = response.body
            require(response.isSuccessful && body != null) { "暂时无法下载更新包。" }
            require(body.contentLength() <= MAX_APK) { "更新包超过允许的大小。" }
            candidate.outputStream().use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        require(size <= MAX_APK) { "更新包超过允许的大小。" }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
        val archive = context.packageManager.getPackageArchiveInfo(candidate.path, signatureFlag())
        require(size > 0 && digest.digest().hex() == hash && archive != null &&
            archive.packageName == RELEASE_PACKAGE && versionOf(archive) == version &&
            signatures(archive) == setOf(RELEASE_SIGNER)) {
            "更新文件校验失败，请重新下载。"
        }
        parent.listFiles()?.filter { it != candidate && it.name.startsWith("incoming-") }
            ?.forEach { it.delete() }
        candidate
    } catch (error: Exception) {
        candidate.delete()
        throw error
    }
}

@Suppress("DEPRECATION")
private fun signatureFlag(): Int =
    if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

@Suppress("DEPRECATION")
private fun versionOf(info: PackageInfo): Long =
    if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

@Suppress("DEPRECATION")
private fun signatures(info: PackageInfo): Set<String> {
    val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
    return signers.orEmpty().map {
        MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex()
    }.toSet()
}

private fun ByteArray.hex(): String = joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
