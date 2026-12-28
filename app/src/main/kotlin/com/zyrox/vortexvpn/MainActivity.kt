package com.zyrox.vortexvpn

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ListAlt
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.zyrox.vortexvpn.core.AppUpdateManager
import com.zyrox.vortexvpn.ui.ConfigsScreen
import com.zyrox.vortexvpn.ui.DashboardScreen
import com.zyrox.vortexvpn.ui.ImportConfigDialog
import com.zyrox.vortexvpn.ui.MonitorScreen
import com.zyrox.vortexvpn.ui.SettingsScreen
import com.zyrox.vortexvpn.ui.SpeedTestScreen
import com.zyrox.vortexvpn.ui.SubscriptionDialog
import com.zyrox.vortexvpn.ui.VortexViewModel
import com.zyrox.vortexvpn.ui.theme.VortexColors
import com.zyrox.vortexvpn.ui.theme.VortexVPNTheme

private data class NavTab(val label: String, val icon: ImageVector)

class MainActivity : ComponentActivity() {
    private val viewModel: VortexViewModel by viewModels()
    private var batteryPromptOpenedAtMs = 0L

    private val batteryPromptLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val elapsedMs = SystemClock.elapsedRealtime() - batteryPromptOpenedAtMs
        val granted = viewModel.refreshBatteryOptimizationState()
        if (granted) {
            viewModel.notifyMessage("Unrestricted background & call shield enabled ✓")
        } else if (elapsedMs < 900L) {
            // OEM ROM suppressed the direct battery popup; open App Info / Battery settings directly
            openFallbackBatterySettings()
        } else {
            viewModel.notifyMessage("Tip: Set Battery usage to 'Unrestricted' for VortexVPN")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            VortexVPNTheme {
                VortexMobileRoot(
                    vm = viewModel,
                    onRequestIgnoreBattery = { openBatteryExemptionPrompt() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppResumed()
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryExemptionPrompt() {
        if (viewModel.refreshBatteryOptimizationState()) {
            viewModel.notifyMessage("Background & call shield is already Unrestricted ✓")
            return
        }
        batteryPromptOpenedAtMs = SystemClock.elapsedRealtime()
        runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            batteryPromptLauncher.launch(intent)
        }.onFailure {
            openFallbackBatterySettings()
        }
    }

    private fun openFallbackBatterySettings() {
        val openedAppDetails = runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
            true
        }.getOrDefault(false)

        if (openedAppDetails) {
            viewModel.notifyMessage("Tap Battery -> 'Unrestricted' (or 'No restrictions'), then come back")
        } else {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                viewModel.notifyMessage("Find VortexVPN -> select 'Don't optimize' / 'Unrestricted'")
            }.onFailure {
                viewModel.notifyMessage("Open Phone Settings -> Apps -> VortexVPN -> Battery -> Unrestricted")
            }
        }
    }
}

@Composable
private fun VortexMobileRoot(
    vm: VortexViewModel,
    onRequestIgnoreBattery: () -> Unit
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val snackState = remember { SnackbarHostState() }
    val toastMsg by vm.toast.collectAsState()
    val telemetry by vm.telemetry.collectAsState()
    val profiles by vm.profiles.collectAsState()
    val showUpdateDialog by vm.showUpdateDialog.collectAsState()
    val updateInfo by vm.updateInfo.collectAsState()
    val isDownloadingUpdate by vm.isDownloadingUpdate.collectAsState()
    val updateDownloadPct by vm.updateDownloadPct.collectAsState()
    val updateProgress by vm.updateProgress.collectAsState()
    val awaitingInstallPermission by vm.awaitingInstallPermission.collectAsState()

    var currentTab by remember { mutableIntStateOf(0) }
    var pendingConnectProfileId by remember { mutableStateOf<String?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    var showSubDialog by remember { mutableStateOf(false) }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            vm.connectWithPermissionGranted(pendingConnectProfileId)
        } else {
            com.zyrox.vortexvpn.vpn.VpnRuntimeState.addLog("VPN consent cancelled or blocked by Android (code=${res.resultCode})")
            vm.notifyMessage("VPN permission was denied or blocked - check Phone Settings -> VPN")
        }
        pendingConnectProfileId = null
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(toastMsg) {
        val m = toastMsg ?: return@LaunchedEffect
        snackState.showSnackbar(m)
        vm.clearToast()
    }

    LaunchedEffect(telemetry.lastError) {
        val err = telemetry.lastError?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val shortMsg = if (err.length > 90) "Connect failed - check red notice or Monitor logs" else err
        snackState.showSnackbar(shortMsg)
    }

    fun requestVpnConnect(profileId: String?) {
        runCatching {
            VpnService.prepare(ctx)
        }.onSuccess { prep ->
            if (prep != null) {
                pendingConnectProfileId = profileId
                runCatching {
                    vpnPermissionLauncher.launch(prep)
                }.onFailure { err ->
                    pendingConnectProfileId = null
                    val msg = "Could not open VPN permission prompt: ${err.message}"
                    com.zyrox.vortexvpn.vpn.VpnRuntimeState.addLog(msg)
                    vm.notifyMessage(msg)
                }
            } else {
                vm.connectWithPermissionGranted(profileId)
            }
        }.onFailure { err ->
            val msg = "VPN prepare failed: ${err.message}"
            com.zyrox.vortexvpn.vpn.VpnRuntimeState.addLog(msg)
            vm.notifyMessage(msg)
        }
    }

    val tabs = listOf(
        NavTab("Shield", Icons.Rounded.PowerSettingsNew),
        NavTab("Configs", Icons.AutoMirrored.Rounded.ListAlt),
        NavTab("Speed", Icons.Rounded.Speed),
        NavTab("Monitor", Icons.Rounded.MonitorHeart),
        NavTab("Settings", Icons.Rounded.Settings)
    )

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(VortexColors.BgRoot),
        containerColor = VortexColors.BgRoot,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            SnackbarHost(hostState = snackState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = VortexColors.BgCardAlt,
                    contentColor = VortexColors.TextPrimary,
                    actionColor = VortexColors.Cyan,
                    dismissActionContentColor = VortexColors.TextSecondary,
                    shape = RoundedCornerShape(12.dp)
                )
            }
        },
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(VortexColors.BgCard)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = VortexColors.Cyan,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "VortexVPN",
                        color = VortexColors.TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                    Spacer(Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(VortexColors.Cyan.copy(alpha = 0.14f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text("v${vm.getCurrentVersionName()}", color = VortexColors.Cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Text(
                    text = "${profiles.size} Config${if (profiles.size == 1) "" else "s"}",
                    color = VortexColors.TextSecondary,
                    fontSize = 12.sp
                )
            }
        },
        bottomBar = {
            NavigationBar(
                containerColor = VortexColors.BgCard,
                contentColor = VortexColors.TextPrimary
            ) {
                tabs.forEachIndexed { idx, tab ->
                    NavigationBarItem(
                        selected = currentTab == idx,
                        onClick = { currentTab = idx },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label, fontSize = 10.5.sp, maxLines = 1) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = VortexColors.Cyan,
                            selectedTextColor = VortexColors.Cyan,
                            indicatorColor = VortexColors.Cyan.copy(alpha = 0.16f),
                            unselectedIconColor = VortexColors.TextMuted,
                            unselectedTextColor = VortexColors.TextMuted
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (currentTab) {
                0 -> DashboardScreen(
                    vm = vm,
                    onRequestConnect = { requestVpnConnect(it) },
                    onOpenImport = { showImportDialog = true },
                    onOpenConfigs = { currentTab = 1 },
                    onRequestIgnoreBattery = onRequestIgnoreBattery
                )
                1 -> ConfigsScreen(
                    vm = vm,
                    onRequestConnect = { id ->
                        currentTab = 0
                        requestVpnConnect(id)
                    },
                    onOpenImport = { showImportDialog = true },
                    onOpenSub = { showSubDialog = true }
                )
                2 -> SpeedTestScreen(vm = vm)
                3 -> MonitorScreen(vm = vm)
                4 -> SettingsScreen(
                    vm = vm,
                    onRequestIgnoreBattery = onRequestIgnoreBattery
                )
            }
        }
    }

    if (showImportDialog) {
        ImportConfigDialog(
            onDismiss = { showImportDialog = false },
            onImport = { raw, grp ->
                vm.importRawText(raw, grp)
                showImportDialog = false
            }
        )
    }

    if (showSubDialog) {
        SubscriptionDialog(
            onDismiss = { showSubDialog = false },
            onImportUrl = { url, grp ->
                vm.importSubscriptionUrl(url, grp)
                showSubDialog = false
            }
        )
    }

    if (showUpdateDialog && updateInfo?.updateAvailable == true) {
        val info = updateInfo!!
        val sizeSuffix = info.apkSizeBytes.takeIf { it > 0L }?.let { " (${AppUpdateManager.formatAdaptiveSize(it)})" }.orEmpty()
        AlertDialog(
            onDismissRequest = { if (!isDownloadingUpdate) vm.dismissUpdateDialog() },
            containerColor = VortexColors.BgCard,
            title = {
                Text(
                    "VortexVPN v${info.latestVersion} Available",
                    color = VortexColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "A new mobile update$sizeSuffix is ready (current v${info.currentVersion}).",
                        color = VortexColors.TextSecondary,
                        fontSize = 12.5.sp
                    )
                    if (!info.releaseNotes.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(VortexColors.BgInput)
                                .padding(10.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(info.releaseNotes, color = VortexColors.TextSecondary, fontSize = 11.5.sp)
                        }
                    }
                    if (isDownloadingUpdate) {
                        val prog = updateProgress
                        LinearProgressIndicator(
                            progress = { (updateDownloadPct / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                            color = VortexColors.Cyan,
                            trackColor = VortexColors.BgInput
                        )
                        val progressLine = if (prog != null && prog.downloadedBytes > 0L) {
                            val dlStr = AppUpdateManager.formatAdaptiveSize(prog.downloadedBytes)
                            val totStr = if (prog.totalBytes > 0L) " / ${AppUpdateManager.formatAdaptiveSize(prog.totalBytes)}" else ""
                            val spdStr = if (prog.speedBytesPerSec > 0L) " • ${AppUpdateManager.formatAdaptiveSize(prog.speedBytesPerSec)}/s" else ""
                            "Downloading APK... $updateDownloadPct% ($dlStr$totStr$spdStr)"
                        } else {
                            "Downloading APK... $updateDownloadPct%"
                        }
                        Text(progressLine, color = VortexColors.Cyan, fontSize = 11.5.sp)
                    } else if (awaitingInstallPermission) {
                        Text(
                            "Allow 'Install unknown apps' for VortexVPN in Settings - the installer will open automatically when you return.",
                            color = VortexColors.Amber,
                            fontSize = 11.5.sp
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { vm.downloadAndInstallUpdate() },
                    enabled = !isDownloadingUpdate,
                    colors = ButtonDefaults.buttonColors(containerColor = VortexColors.Emerald, contentColor = Color(0xFF031A11))
                ) {
                    val btnLabel = when {
                        isDownloadingUpdate -> "Downloading..."
                        awaitingInstallPermission -> "Install Ready Update"
                        else -> "Download & Install"
                    }
                    Text(btnLabel, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                if (!isDownloadingUpdate) {
                    TextButton(onClick = { vm.dismissUpdateDialog() }) {
                        Text("Later", color = VortexColors.TextSecondary)
                    }
                }
            }
        )
    }
}
