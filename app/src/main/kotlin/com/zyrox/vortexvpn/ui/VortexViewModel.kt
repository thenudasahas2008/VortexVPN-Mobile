package com.zyrox.vortexvpn.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zyrox.vortexvpn.core.ApkDownloadProgress
import com.zyrox.vortexvpn.core.AppUpdateManager
import com.zyrox.vortexvpn.core.InstallLaunchOutcome
import com.zyrox.vortexvpn.core.MobileUpdateInfo
import com.zyrox.vortexvpn.core.SpeedTestEngine
import com.zyrox.vortexvpn.core.UriParser
import com.zyrox.vortexvpn.data.AppSettings
import com.zyrox.vortexvpn.data.ConnectionPhase
import com.zyrox.vortexvpn.data.ProfileStore
import com.zyrox.vortexvpn.data.SiteCheckResult
import com.zyrox.vortexvpn.data.VpnProfile
import com.zyrox.vortexvpn.vpn.VortexVpnService
import com.zyrox.vortexvpn.vpn.VpnRuntimeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class VortexViewModel(app: Application) : AndroidViewModel(app) {
    private val store = ProfileStore(app)

    val telemetry = VpnRuntimeState.telemetry
    val logs = VpnRuntimeState.logs
    val chartSamples = VpnRuntimeState.chartSamples
    val speedTestProgress = VpnRuntimeState.speedTestProgress
    val speedTests = VpnRuntimeState.speedTests

    private val _profiles = MutableStateFlow(store.loadProfiles())
    val profiles: StateFlow<List<VpnProfile>> = _profiles.asStateFlow()

    private val _settings = MutableStateFlow(store.loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()

    private val _isPingingAll = MutableStateFlow(false)
    val isPingingAll: StateFlow<Boolean> = _isPingingAll.asStateFlow()

    private val _isRunningSpeedTest = MutableStateFlow(false)
    val isRunningSpeedTest: StateFlow<Boolean> = _isRunningSpeedTest.asStateFlow()

    private val _siteCheckResult = MutableStateFlow<SiteCheckResult?>(null)
    val siteCheckResult: StateFlow<SiteCheckResult?> = _siteCheckResult.asStateFlow()

    private val _isCheckingSite = MutableStateFlow(false)
    val isCheckingSite: StateFlow<Boolean> = _isCheckingSite.asStateFlow()

    private val _updateInfo = MutableStateFlow<MobileUpdateInfo?>(null)
    val updateInfo: StateFlow<MobileUpdateInfo?> = _updateInfo.asStateFlow()

    private val _showUpdateDialog = MutableStateFlow(false)
    val showUpdateDialog: StateFlow<Boolean> = _showUpdateDialog.asStateFlow()

    private val _isCheckingUpdates = MutableStateFlow(false)
    val isCheckingUpdates: StateFlow<Boolean> = _isCheckingUpdates.asStateFlow()

    private val _isDownloadingUpdate = MutableStateFlow(false)
    val isDownloadingUpdate: StateFlow<Boolean> = _isDownloadingUpdate.asStateFlow()

    private val _updateDownloadPct = MutableStateFlow(0)
    val updateDownloadPct: StateFlow<Int> = _updateDownloadPct.asStateFlow()

    private val _updateProgress = MutableStateFlow<ApkDownloadProgress?>(null)
    val updateProgress: StateFlow<ApkDownloadProgress?> = _updateProgress.asStateFlow()

    private val _awaitingInstallPermission = MutableStateFlow(false)
    val awaitingInstallPermission: StateFlow<Boolean> = _awaitingInstallPermission.asStateFlow()

    private val _batteryOptimizationIgnored = MutableStateFlow(isBatteryOptimizationIgnored())
    val batteryOptimizationIgnored: StateFlow<Boolean> = _batteryOptimizationIgnored.asStateFlow()

    private var pendingInstallApk: File? = null

    init {
        VpnRuntimeState.setSpeedTests(store.loadSpeedTests())
        // Reconnect active VPN automatically if app restarted after an in-place APK update
        val reconnectFile = File(getApplication<Application>().filesDir, "reconnect_after_update")
        if (reconnectFile.exists()) {
            val pid = runCatching { reconnectFile.readText().trim() }.getOrNull()
            reconnectFile.delete()
            if (!pid.isNullOrEmpty() && android.net.VpnService.prepare(getApplication()) == null) {
                viewModelScope.launch {
                    delay(450)
                    connectWithPermissionGranted(pid)
                }
            }
        }
        // Silent background check at launch - pops up update modal automatically if newer APK is released
        viewModelScope.launch {
            delay(1600)
            checkForUpdates(silent = true, openPopupIfAvailable = true)
        }
    }

    fun getCurrentVersionName(): String {
        val app = getApplication<Application>()
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.packageManager.getPackageInfo(app.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0)).versionName
            } else {
                @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(app.packageName, 0).versionName
            }
        }.getOrNull() ?: "1.0.3"
    }

    private fun effectiveHttpPort(): Int =
        if (telemetry.value.phase == ConnectionPhase.CONNECTED) VpnRuntimeState.activeHttpPort
        else _settings.value.httpPort

    fun dismissUpdateDialog() {
        _showUpdateDialog.value = false
    }

    fun checkForUpdates(silent: Boolean = false, openPopupIfAvailable: Boolean = true) {
        if (_isCheckingUpdates.value) return
        _isCheckingUpdates.value = true
        viewModelScope.launch {
            val viaVpn = telemetry.value.phase == ConnectionPhase.CONNECTED
            val res = AppUpdateManager.checkLatestRelease(
                currentVersion = getCurrentVersionName(),
                viaVpn = viaVpn,
                httpPort = effectiveHttpPort()
            )
            res.onSuccess { info ->
                _updateInfo.value = info
                if (info.updateAvailable && openPopupIfAvailable) {
                    _showUpdateDialog.value = true
                } else if (!silent) {
                    showMessage(
                        if (info.updateAvailable) "New version v${info.latestVersion} available!"
                        else "You are on the latest version (v${info.currentVersion})"
                    )
                }
            }.onFailure { err ->
                if (!silent) showMessage("Update check failed: ${err.message}")
            }
            _isCheckingUpdates.value = false
        }
    }

    fun downloadAndInstallUpdate() {
        val info = _updateInfo.value ?: return
        val url = info.apkDownloadUrl ?: return
        if (_isDownloadingUpdate.value) return

        val readyApk = pendingInstallApk
        if (readyApk != null && AppUpdateManager.isValidApkFile(readyApk, info.apkSizeBytes)) {
            handleInstallOutcome(readyApk)
            return
        }

        _isDownloadingUpdate.value = true
        _updateDownloadPct.value = 0
        _updateProgress.value = ApkDownloadProgress(0, 0L, info.apkSizeBytes, 0L)
        _awaitingInstallPermission.value = false
        viewModelScope.launch {
            val viaVpn = telemetry.value.phase == ConnectionPhase.CONNECTED
            val res = AppUpdateManager.downloadApk(
                context = getApplication(),
                downloadUrl = url,
                targetVersion = info.latestVersion,
                expectedSizeBytes = info.apkSizeBytes,
                viaVpn = viaVpn,
                httpPort = effectiveHttpPort(),
                onProgress = { prog ->
                    _updateDownloadPct.value = prog.percent
                    _updateProgress.value = prog
                }
            )
            _isDownloadingUpdate.value = false
            res.onSuccess { file ->
                pendingInstallApk = file
                handleInstallOutcome(file)
            }.onFailure { err ->
                _updateProgress.value = null
                showMessage("Update download failed: ${err.message}")
            }
        }
    }

    private fun handleInstallOutcome(apkFile: File) {
        val snap = telemetry.value
        val activeId = if (snap.phase == ConnectionPhase.CONNECTED || snap.phase == ConnectionPhase.CONNECTING || snap.phase == ConnectionPhase.RECONNECTING) {
            snap.profileId ?: _settings.value.selectedProfileId
        } else null
        when (val outcome = AppUpdateManager.tryLaunchApkInstaller(getApplication(), apkFile)) {
            InstallLaunchOutcome.Launched -> {
                _awaitingInstallPermission.value = false
                _showUpdateDialog.value = false
                if (!activeId.isNullOrEmpty()) {
                    runCatching {
                        File(getApplication<Application>().filesDir, "reconnect_after_update").writeText(activeId)
                    }
                }
            }
            InstallLaunchOutcome.NeedsUnknownSourcesPermission -> {
                _awaitingInstallPermission.value = true
                showMessage("Enable 'Allow from this source' - VortexVPN will auto-open installer when you return")
            }
            is InstallLaunchOutcome.Failed -> {
                _awaitingInstallPermission.value = false
                showMessage(outcome.message)
            }
        }
    }

    fun onAppResumed() {
        refreshBatteryOptimizationState()
        val pending = pendingInstallApk
        if (_awaitingInstallPermission.value && pending != null && pending.exists()) {
            val canInstall = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                getApplication<Application>().packageManager.canRequestPackageInstalls()
            if (canInstall) {
                handleInstallOutcome(pending)
            }
        }
    }

    fun refreshBatteryOptimizationState(): Boolean {
        val ignored = isBatteryOptimizationIgnored()
        _batteryOptimizationIgnored.value = ignored
        return ignored
    }

    fun notifyMessage(msg: String) {
        showMessage(msg)
    }

    fun clearToast() {
        _toast.value = null
    }

    private fun showMessage(msg: String) {
        _toast.value = msg
    }

    fun isBatteryOptimizationIgnored(): Boolean {
        val pm = getApplication<Application>().getSystemService(PowerManager::class.java) ?: return true
        return pm.isIgnoringBatteryOptimizations(getApplication<Application>().packageName)
    }

    fun selectProfile(profileId: String) {
        val next = _settings.value.copy(selectedProfileId = profileId)
        _settings.value = next
        store.saveSettings(next)
    }

    fun saveSettings(next: AppSettings) {
        _settings.value = next
        store.saveSettings(next)
        val cur = telemetry.value
        if (cur.phase == ConnectionPhase.CONNECTED || cur.phase == ConnectionPhase.CONNECTING || cur.phase == ConnectionPhase.RECONNECTING) {
            val activeId = cur.profileId ?: next.selectedProfileId
            if (activeId != null) {
                VortexVpnService.startConnect(getApplication(), activeId)
                showMessage("Settings saved & applied to active tunnel")
                return
            }
        }
        showMessage("Settings saved")
    }

    fun importRawText(raw: String, groupName: String = "Imported") {
        UriParser.parseImportText(raw, groupName.ifBlank { "Imported" })
            .onSuccess { imported ->
                val updated = _profiles.value + imported
                _profiles.value = updated
                store.saveProfiles(updated)
                if (_settings.value.selectedProfileId == null && updated.isNotEmpty()) {
                    selectProfile(updated.first().id)
                }
                VpnRuntimeState.addLog("Imported ${imported.size} config(s) into '$groupName'")
                showMessage("Imported ${imported.size} config(s)")
            }
            .onFailure { err ->
                showMessage(err.message ?: "Import failed")
            }
    }

    fun importFromClipboard() {
        val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(getApplication())?.toString().orEmpty()
        } else ""
        if (text.isBlank()) {
            showMessage("Clipboard is empty")
            return
        }
        importRawText(text, "Clipboard")
    }

    fun importFromFileUri(uri: Uri) {
        viewModelScope.launch {
            val content = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.bufferedReader()?.use {
                        it.readText()
                    }.orEmpty()
                }.getOrElse { "" }
            }
            if (content.isBlank()) {
                showMessage("Could not read selected file")
            } else {
                importRawText(content, "File")
            }
        }
    }

    fun importSubscriptionUrl(url: String, groupName: String) {
        val trimmed = url.trim()
        if (!(trimmed.startsWith("http://") || trimmed.startsWith("https://"))) {
            showMessage("Subscription URL must start with http:// or https://")
            return
        }
        viewModelScope.launch {
            val viaVpn = telemetry.value.phase == ConnectionPhase.CONNECTED
            val res = SpeedTestEngine.fetchSubscription(trimmed, viaVpn, effectiveHttpPort())
            res.onSuccess { body ->
                importRawText(body, groupName.ifBlank { "Subscription" })
            }.onFailure { err ->
                showMessage("Subscription error: ${err.message}")
            }
        }
    }

    fun updateProfile(updatedProfile: VpnProfile) {
        val next = _profiles.value.map { if (it.id == updatedProfile.id) updatedProfile else it }
        _profiles.value = next
        store.saveProfiles(next)
        VpnRuntimeState.addLog("Updated config '${updatedProfile.name}'")
        showMessage("Config updated")
    }

    fun deleteProfile(profileId: String) {
        val next = _profiles.value.filterNot { it.id == profileId }
        _profiles.value = next
        store.saveProfiles(next)
        if (_settings.value.selectedProfileId == profileId) {
            val nextSel = next.firstOrNull()?.id
            val nextSettings = _settings.value.copy(selectedProfileId = nextSel)
            _settings.value = nextSettings
            store.saveSettings(nextSettings)
        }
        showMessage("Config removed")
    }

    fun pingAllNodes() {
        if (_isPingingAll.value) return
        _isPingingAll.value = true
        viewModelScope.launch {
            val cur = _profiles.value
            val results = withContext(Dispatchers.IO) {
                cur.map { prof ->
                    async {
                        val rtt = SpeedTestEngine.pingServerTcp(prof.server, prof.port)
                        prof.id to rtt
                    }
                }.awaitAll().toMap()
            }
            val nowIso = java.time.Instant.now().toString()
            val updated = _profiles.value.map { p ->
                if (results.containsKey(p.id)) p.copy(latencyMs = results[p.id], lastTestedAt = nowIso) else p
            }
            _profiles.value = updated
            store.saveProfiles(updated)
            _isPingingAll.value = false
            showMessage("Pinged ${results.size} node(s)")
        }
    }

    fun connectWithPermissionGranted(profileId: String? = null) {
        val targetId = profileId ?: _settings.value.selectedProfileId ?: _profiles.value.firstOrNull()?.id
        if (targetId == null) {
            showMessage("Please import a server config first")
            return
        }
        selectProfile(targetId)
        VortexVpnService.startConnect(getApplication(), targetId)
    }

    fun disconnectFromAppOnly() {
        VortexVpnService.requestDisconnect(getApplication())
        showMessage("Disconnecting safely...")
    }

    fun runSpeedTest() {
        if (_isRunningSpeedTest.value) return
        _isRunningSpeedTest.value = true
        viewModelScope.launch {
            val snap = telemetry.value
            val viaVpn = snap.phase == ConnectionPhase.CONNECTED
            val name = snap.profileName ?: "VPN"
            val res = SpeedTestEngine.runSpeedTest(
                viaVpn = viaVpn,
                httpPort = effectiveHttpPort(),
                profileName = name,
                onProgress = { p -> VpnRuntimeState.updateSpeedTestProgress(p) }
            )
            res.onSuccess { entry ->
                val next = (listOf(entry) + speedTests.value).take(25)
                VpnRuntimeState.setSpeedTests(next)
                store.saveSpeedTests(next)
                VpnRuntimeState.addLog(
                    String.format(
                        java.util.Locale.US,
                        "Speed test done: %.1f Mbps ↓ / %.1f Mbps ↑ | Ping %.0f ms",
                        entry.downloadMbps,
                        entry.uploadMbps,
                        entry.pingMs
                    )
                )
                showMessage("Speed test complete")
            }.onFailure { err ->
                showMessage("Speed test failed: ${err.message}")
            }
            _isRunningSpeedTest.value = false
        }
    }

    fun checkSite(target: String) {
        if (_isCheckingSite.value) return
        _isCheckingSite.value = true
        viewModelScope.launch {
            val viaVpn = telemetry.value.phase == ConnectionPhase.CONNECTED
            val res = SpeedTestEngine.checkSiteAccess(
                target.ifBlank { "online-fix.me" },
                viaVpn,
                effectiveHttpPort()
            )
            _siteCheckResult.value = res
            _isCheckingSite.value = false
        }
    }
}
