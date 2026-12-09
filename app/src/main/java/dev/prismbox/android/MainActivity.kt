package dev.prismbox.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.prismbox.android.core.CoreController
import dev.prismbox.android.core.CoreRunState
import dev.prismbox.android.model.ServiceMode
import dev.prismbox.android.ui.MainViewModel
import dev.prismbox.android.ui.screens.DiagnosticsScreen
import dev.prismbox.android.ui.screens.HomeScreen
import dev.prismbox.android.ui.screens.RoutingAndEmulatorScreen
import dev.prismbox.android.ui.screens.SubscriptionsScreen
import dev.prismbox.android.ui.theme.PrismBoxTheme
import kotlinx.coroutines.flow.collectLatest

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            CoreController.startCoreService(this)
        } else {
            viewModel.emitMessage("未授予 VPN 权限，若在受限模拟器中可切换为「纯代理端口模式」")
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Notification permission optional for core tunnel */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()
        intent?.dataString?.let { viewModel.handleDeepLinkUrl(it) }

        setContent {
            PrismBoxTheme {
                PrismBoxRoot(
                    viewModel = viewModel,
                    onToggleProxy = { handleStartOrStop() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.dataString?.let { viewModel.handleDeepLinkUrl(it) }
    }

    private fun handleStartOrStop() {
        val runState = CoreController.telemetry.value.runState
        if (runState == CoreRunState.RUNNING || runState == CoreRunState.STARTING) {
            CoreController.stopCoreService(this)
            return
        }

        val store = viewModel.store.value
        if (store.nodes.isEmpty()) {
            viewModel.emitMessage("请先导入或新建至少一个代理节点")
            return
        }

        if (store.settings.serviceMode == ServiceMode.VPN_TUN) {
            val prepareIntent = VpnService.prepare(this)
            if (prepareIntent != null) {
                vpnPermissionLauncher.launch(prepareIntent)
                return
            }
        }
        CoreController.startCoreService(this)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

private data class NavDestination(val title: String, val icon: ImageVector)

@Composable
private fun PrismBoxRoot(
    viewModel: MainViewModel,
    onToggleProxy: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val configuration = LocalConfiguration.current
    // Wide screen layout automatically activates on Android Emulators (landscape) & Tablets
    val isWideScreen = configuration.screenWidthDp >= 640

    val store by viewModel.store.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val connections by viewModel.connections.collectAsStateWithLifecycle()
    val isBatchTesting by viewModel.isBatchTesting.collectAsStateWithLifecycle()
    val isUpdatingSubs by viewModel.isUpdatingSubs.collectAsStateWithLifecycle()
    val installedApps by viewModel.installedApps.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    var currentTab by rememberSaveable { mutableIntStateOf(0) }

    val destinations = remember {
        listOf(
            NavDestination("节点", Icons.Default.Dns),
            NavDestination("订阅", Icons.Default.CloudSync),
            NavDestination("路由与模拟器", Icons.Default.Route),
            NavDestination("诊断日志", Icons.Default.Terminal)
        )
    }

    LaunchedEffect(Unit) {
        viewModel.toastEvents.collectLatest { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            if (!isWideScreen) {
                NavigationBar {
                    destinations.forEachIndexed { idx, dest ->
                        NavigationBarItem(
                            selected = currentTab == idx,
                            onClick = { currentTab = idx },
                            icon = { Icon(dest.icon, contentDescription = dest.title) },
                            label = { Text(dest.title) }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (isWideScreen) {
                NavigationRail {
                    destinations.forEachIndexed { idx, dest ->
                        NavigationRailItem(
                            selected = currentTab == idx,
                            onClick = { currentTab = idx },
                            icon = { Icon(dest.icon, contentDescription = dest.title) },
                            label = { Text(dest.title) }
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                when (currentTab) {
                    0 -> HomeScreen(
                        store = store,
                        telemetry = telemetry,
                        envReport = viewModel.environmentReport,
                        kernelVersion = viewModel.kernelVersion,
                        isBatchTesting = isBatchTesting,
                        isUpdatingSubs = isUpdatingSubs,
                        onToggleConnection = onToggleProxy,
                        onSelectGroup = { viewModel.selectGroup(it) },
                        onSelectNode = { viewModel.clickNode(context, it) },
                        onSwitchRoutingMode = { viewModel.switchRoutingMode(it) },
                        onTestGroupLatency = { viewModel.testCurrentGroupLatency() },
                        onTestRealUrlDelay = { viewModel.testActiveRealUrlDelay() },
                        onSortByLatency = { viewModel.sortCurrentGroupByLatency() },
                        onCleanInvalidNodes = { viewModel.cleanUnavailableAndDuplicateNodes() },
                        onImportClipboard = { viewModel.importFromClipboard(context) },
                        onImportRawText = { viewModel.importRawTextOrUrl(it) },
                        onRefreshCurrentGroup = {
                            store.groups.firstOrNull { it.id == store.selectedGroupId }
                                ?.let { viewModel.refreshSubscriptionGroup(it) }
                        },
                        onSaveNode = { viewModel.saveNode(context, it) },
                        onDeleteNode = { viewModel.deleteNode(it) },
                        onDuplicateNode = { viewModel.duplicateNode(it) },
                        onCopyShareLink = { viewModel.copyNodeShareLink(context, it) }
                    )

                    1 -> SubscriptionsScreen(
                        store = store,
                        isUpdating = isUpdatingSubs,
                        onSaveGroup = { g, fetch -> viewModel.saveSubscriptionGroup(g, fetch) },
                        onDeleteGroup = { viewModel.deleteSubscriptionGroup(it) },
                        onRefreshGroup = { viewModel.refreshSubscriptionGroup(it) },
                        onRefreshAll = { viewModel.refreshAllRemoteSubscriptions() },
                        onExportBackup = {
                            val json = (context.applicationContext as PrismBoxApp).repository.exportBackupJson()
                            viewModel.copyToClipboard(context, "PrismBox Backup", json)
                            viewModel.emitMessage("已复制全量备份 JSON 到剪贴板")
                        },
                        onImportBackup = { raw ->
                            val ok = (context.applicationContext as PrismBoxApp).repository.importBackupJson(raw)
                            viewModel.emitMessage(if (ok) "成功恢复备份数据" else "备份格式解析失败")
                        }
                    )

                    2 -> RoutingAndEmulatorScreen(
                        settings = store.settings,
                        envReport = viewModel.environmentReport,
                        installedApps = installedApps,
                        onLoadApps = { viewModel.loadInstalledAppsIfNeeded(context) },
                        onUpdateSettings = { transform -> viewModel.updateSettings(context, true, transform) }
                    )

                    3 -> DiagnosticsScreen(
                        logs = logs,
                        connections = connections,
                        onClearLogs = { CoreController.clearAppLogs() },
                        onCopyText = { txt ->
                            viewModel.copyToClipboard(context, "PrismBox Diagnostics", txt)
                            viewModel.emitMessage("已复制到剪贴板")
                        },
                        onCloseAllConnections = { CoreController.closeAllActiveConnections() }
                    )
                }
            }
        }
    }
}
