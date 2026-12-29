package dev.easytouch.rv

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.easytouch.rv.ui.ThermostatViewModel
import dev.easytouch.rv.ui.screens.DashboardScreen
import dev.easytouch.rv.ui.screens.DiagnosticsScreen
import dev.easytouch.rv.ui.screens.SensorsScreen
import dev.easytouch.rv.ui.screens.SettingsAndToolsScreen
import dev.easytouch.rv.ui.screens.SetupAndScanScreen
import dev.easytouch.rv.ui.theme.EasyTouchOpenTheme

private enum class AppTab(val label: String, val icon: ImageVector) {
    CONTROL("Control", Icons.Rounded.Thermostat),
    SENSORS("Sensors", Icons.Rounded.Sensors),
    DEVICES("Devices", Icons.Rounded.Bluetooth),
    DIAGNOSTICS("Diag", Icons.Rounded.MonitorHeart),
    TOOLS("Tools", Icons.Rounded.Build),
}

class MainActivity : ComponentActivity() {
    private val viewModel: ThermostatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            EasyTouchOpenRoot(viewModel = viewModel)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EasyTouchOpenRoot(viewModel: ThermostatViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var currentTab by rememberSaveable { mutableStateOf(AppTab.CONTROL) }
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current

    val blePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.onPermissionsUpdated()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        viewModel.onPermissionsUpdated()
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onAppResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(context, viewModel) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                    val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (btState == BluetoothAdapter.STATE_ON || btState == BluetoothAdapter.STATE_OFF) {
                        viewModel.onBluetoothStateChanged()
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.snackbarEvents.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    EasyTouchOpenTheme(darkOverride = state.preferences.darkThemeOverride) {
        Scaffold(
            topBar = {
                TopAppBar(
                    expandedHeight = 52.dp,
                    title = {
                        Text(
                            text = when (currentTab) {
                                AppTab.CONTROL -> "EasyTouch Open"
                                AppTab.SENSORS -> "BT Sensors & Comfort"
                                AppTab.DEVICES -> "Devices & Cloud"
                                AppTab.DIAGNOSTICS -> "Roof Telemetry & Diag"
                                AppTab.TOOLS -> "Settings & Tools"
                            },
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                NavigationBar {
                    AppTab.entries.forEach { tab ->
                        val alertCount = if (tab == AppTab.CONTROL) state.activeAlerts.size else 0
                        NavigationBarItem(
                            selected = currentTab == tab,
                            onClick = { currentTab = tab },
                            icon = {
                                if (alertCount > 0) {
                                    BadgedBox(badge = { Badge { Text("$alertCount") } }) {
                                        Icon(tab.icon, contentDescription = tab.label)
                                    }
                                } else {
                                    Icon(tab.icon, contentDescription = tab.label)
                                }
                            },
                            label = { Text(tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            },
        ) { innerPadding ->
            val requestBlePerms = {
                blePermissionLauncher.launch(viewModel.requiredBlePermissions())
            }
            val requestNotifPerm = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }

            when (currentTab) {
                AppTab.CONTROL -> DashboardScreen(
                    state = state,
                    viewModel = viewModel,
                    onRequestBlePermissions = requestBlePerms,
                    onOpenDevicesTab = { currentTab = AppTab.DEVICES },
                    onOpenDiagnosticsTab = { currentTab = AppTab.DIAGNOSTICS },
                    modifier = Modifier.padding(innerPadding),
                )
                AppTab.SENSORS -> SensorsScreen(
                    state = state,
                    viewModel = viewModel,
                    onRequestBlePermissions = requestBlePerms,
                    onRequestNotificationPermission = requestNotifPerm,
                    modifier = Modifier.padding(innerPadding),
                )
                AppTab.DEVICES -> SetupAndScanScreen(
                    state = state,
                    viewModel = viewModel,
                    onRequestBlePermissions = requestBlePerms,
                    onDeviceSelected = { currentTab = AppTab.CONTROL },
                    modifier = Modifier.padding(innerPadding),
                )
                AppTab.DIAGNOSTICS -> DiagnosticsScreen(
                    state = state,
                    viewModel = viewModel,
                    modifier = Modifier.padding(innerPadding),
                )
                AppTab.TOOLS -> SettingsAndToolsScreen(
                    state = state,
                    viewModel = viewModel,
                    onRequestBlePermissions = requestBlePerms,
                    onRequestNotificationPermission = requestNotifPerm,
                    modifier = Modifier.padding(innerPadding),
                )
            }
        }
    }
}
