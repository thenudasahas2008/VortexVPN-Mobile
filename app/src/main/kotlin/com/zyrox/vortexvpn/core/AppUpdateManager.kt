package com.zyrox.vortexvpn.core

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

data class MobileUpdateInfo(
    val currentVersion: String,
    val latestVersion: String?,
    val apkDownloadUrl: String?,
    val releaseNotes: String?,
    val updateAvailable: Boolean
)

object AppUpdateManager {
    private const val REPO_LATEST_API =
        "https://api.github.com/repos/thenudasahas2008/VortexVPN-Mobile/releases/latest"
    private val json = Json { ignoreUnknownKeys = true }

    fun parseSemver(raw: String): Triple<Int, Int, Int> {
        val clean = raw.trim().trimStart('v', 'V').substringBefore('-').substringBefore(' ')
        val parts = clean.split('.').mapNotNull { it.toIntOrNull() }
        return Triple(
            parts.getOrElse(0) { 0 },
            parts.getOrElse(1) { 0 },
            parts.getOrElse(2) { 0 }
        )
    }

    fun isNewerVersion(candidate: String, current: String): Boolean {
        val (c1, c2, c3) = parseSemver(candidate)
        val (v1, v2, v3) = parseSemver(current)
        if (c1 != v1) return c1 > v1
        if (c2 != v2) return c2 > v2
        return c3 > v3
    }

    suspend fun checkLatestRelease(
        currentVersion: String,
        viaVpn: Boolean,
        httpPort: Int
    ): Result<MobileUpdateInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val proxy = if (viaVpn) Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpPort)) else Proxy.NO_PROXY
            val body = runCatching { fetchText(REPO_LATEST_API, proxy) }
                .recoverCatching { fetchText(REPO_LATEST_API, Proxy.NO_PROXY) }
                .getOrThrow()

            val obj = json.parseToJsonElement(body).jsonObject
            val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull?.trim()
                ?: error("Release tag missing")
            val latestVer = tag.trimStart('v', 'V')
            val notes = obj["body"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val apkUrl = obj["assets"]?.jsonArray?.firstNotNullOfOrNull { el ->
                val a = el.jsonObject
                val name = a["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (name.endsWith(".apk", ignoreCase = true)) {
                    a["browser_download_url"]?.jsonPrimitive?.contentOrNull
                } else null
            }
            val avail = !apkUrl.isNullOrBlank() && isNewerVersion(latestVer, currentVersion)
            MobileUpdateInfo(
                currentVersion = currentVersion,
                latestVersion = latestVer,
                apkDownloadUrl = apkUrl,
                releaseNotes = notes,
                updateAvailable = avail
            )
        }
    }

    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        viaVpn: Boolean,
        httpPort: Int,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(updatesDir, "VortexVPN-update.apk")
            if (outFile.exists()) outFile.delete()

            val proxy = if (viaVpn) Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpPort)) else Proxy.NO_PROXY
            val conn = runCatching { openUrl(downloadUrl, proxy, 30000) }
                .recoverCatching { openUrl(downloadUrl, Proxy.NO_PROXY, 30000) }
                .getOrThrow()

            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                error("Download failed (HTTP $code)")
            }

            val total = conn.contentLengthLong
            var readSoFar = 0L
            conn.inputStream.use { input ->
                outFile.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readSoFar += n
                        if (total > 0) {
                            onProgress(((readSoFar * 100L) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            conn.disconnect()

            if (!outFile.exists() || outFile.length() < 1024L) {
                error("Downloaded APK file is incomplete")
            }
            val header = outFile.inputStream().use { ins ->
                val b = ByteArray(2)
                ins.read(b)
                b
            }
            if (header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) {
                error("Downloaded file is not a valid Android APK")
            }
            onProgress(100)
            outFile
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Result<Unit> = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val permIntent = Intent(
                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                android.net.Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(permIntent)
            error("Please allow 'Install unknown apps' for VortexVPN, then tap Download & Install again")
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    private fun openUrl(urlStr: String, proxy: Proxy, timeoutMs: Int): HttpURLConnection {
        val conn = URL(urlStr).openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "VortexVPN-Mobile/1.0")
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        return conn
    }

    private fun fetchText(urlStr: String, proxy: Proxy): String {
        val conn = openUrl(urlStr, proxy, 8000)
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        if (code !in 200..299) error("GitHub API returned HTTP $code")
        return text
    }
}
