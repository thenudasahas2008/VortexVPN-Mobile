package com.zyrox.vortexvpn.core

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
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
import java.util.Locale

data class MobileUpdateInfo(
    val currentVersion: String,
    val latestVersion: String?,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long = 0L,
    val releaseNotes: String?,
    val updateAvailable: Boolean
)

data class ApkDownloadProgress(
    val percent: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long
)

sealed interface InstallLaunchOutcome {
    data object Launched : InstallLaunchOutcome
    data object NeedsUnknownSourcesPermission : InstallLaunchOutcome
    data class Failed(val message: String) : InstallLaunchOutcome
}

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
            val asset = obj["assets"]?.jsonArray?.firstNotNullOfOrNull { el ->
                val a = el.jsonObject
                val name = a["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (name.endsWith(".apk", ignoreCase = true)) a else null
            }
            val apkUrl = asset?.get("browser_download_url")?.jsonPrimitive?.contentOrNull
            val apkSize = asset?.get("size")?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
            val avail = !apkUrl.isNullOrBlank() && isNewerVersion(latestVer, currentVersion)
            MobileUpdateInfo(
                currentVersion = currentVersion,
                latestVersion = latestVer,
                apkDownloadUrl = apkUrl,
                apkSizeBytes = apkSize,
                releaseNotes = notes,
                updateAvailable = avail
            )
        }
    }

    fun formatAdaptiveSize(bytes: Long): String = when {
        bytes < 1024L -> "${bytes.coerceAtLeast(0L)} B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    fun isValidApkFile(file: File, expectedBytes: Long = 0L): Boolean {
        if (!file.exists() || file.length() < 100_000L) return false
        if (expectedBytes > 0L && file.length() != expectedBytes) return false
        val header = runCatching {
            file.inputStream().use { ins ->
                val b = ByteArray(2)
                if (ins.read(b) == 2) b else null
            }
        }.getOrNull() ?: return false
        return header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
    }

    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        targetVersion: String?,
        expectedSizeBytes: Long,
        viaVpn: Boolean,
        httpPort: Int,
        onProgress: (ApkDownloadProgress) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val safeVer = (targetVersion ?: "latest").replace(Regex("[^A-Za-z0-9._-]"), "_")
            val outFile = File(updatesDir, "VortexVPN-$safeVer.apk")

            if (isValidApkFile(outFile, expectedSizeBytes)) {
                val cachedSize = outFile.length()
                onProgress(ApkDownloadProgress(100, cachedSize, cachedSize, 0L))
                return@runCatching outFile
            }

            // Clean stale updates & temp files before fetching
            updatesDir.listFiles()?.forEach { f ->
                if (f.name != outFile.name) f.delete()
            }
            val tmpFile = File(updatesDir, "${outFile.name}.tmp")
            if (tmpFile.exists()) tmpFile.delete()

            val proxy = if (viaVpn) Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpPort)) else Proxy.NO_PROXY
            val conn = runCatching { openUrl(downloadUrl, proxy, 30000) }
                .recoverCatching { openUrl(downloadUrl, Proxy.NO_PROXY, 30000) }
                .getOrThrow()

            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                error("Download failed (HTTP $code)")
            }

            val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSizeBytes
            var readSoFar = 0L
            val startMs = SystemClock.elapsedRealtime()
            var lastEmitMs = 0L
            conn.inputStream.use { input ->
                tmpFile.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readSoFar += n
                        val nowMs = SystemClock.elapsedRealtime()
                        if (nowMs - lastEmitMs >= 120L) {
                            lastEmitMs = nowMs
                            val elapsedSec = ((nowMs - startMs).coerceAtLeast(100L)) / 1000.0
                            val speed = (readSoFar / elapsedSec).toLong()
                            val pct = if (total > 0L) ((readSoFar * 100L) / total).toInt().coerceIn(0, 99) else 0
                            onProgress(ApkDownloadProgress(pct, readSoFar, total, speed))
                        }
                    }
                }
            }
            conn.disconnect()

            if (!isValidApkFile(tmpFile)) {
                tmpFile.delete()
                error("Downloaded file is incomplete or not a valid Android APK")
            }
            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            val finalSize = outFile.length()
            val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(100L)) / 1000.0
            onProgress(ApkDownloadProgress(100, finalSize, finalSize, (finalSize / elapsedSec).toLong()))
            outFile
        }
    }

    fun tryLaunchApkInstaller(context: Context, apkFile: File): InstallLaunchOutcome {
        if (!apkFile.exists()) {
            return InstallLaunchOutcome.Failed("Update APK missing - please tap Download & Install again")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            return runCatching {
                val permIntent = Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(permIntent)
                InstallLaunchOutcome.NeedsUnknownSourcesPermission
            }.getOrElse { err ->
                InstallLaunchOutcome.Failed("Open Settings -> Install unknown apps -> Allow VortexVPN (${err.message})")
            }
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            }
            context.startActivity(intent)
            InstallLaunchOutcome.Launched
        }.getOrElse { err ->
            InstallLaunchOutcome.Failed(err.message ?: "Could not launch Android package installer")
        }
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
