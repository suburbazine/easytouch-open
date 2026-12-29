package dev.easytouch.rv

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.easytouch.rv.ble.BleScanner
import dev.easytouch.rv.ble.BleThermostatTransport
import dev.easytouch.rv.cloud.CloudMqttTransport
import dev.easytouch.rv.cloud.MicroAirAwsClient
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.LogSeverity
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.data.SecureVault
import dev.easytouch.rv.data.ThermostatRepository
import dev.easytouch.rv.mob.MobBleAdvertiser
import dev.easytouch.rv.mob.MobCodec
import dev.easytouch.rv.sensors.BtEnvSensorScanner
import dev.easytouch.rv.sensors.ClimateAlertNotifier
import dev.easytouch.rv.transport.DualTransportArbiter
import dev.easytouch.rv.widget.EasyTouchWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class EasyTouchApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var logger: ProtocolLogger
        private set
    lateinit var vault: SecureVault
        private set
    lateinit var repository: ThermostatRepository
        private set
    lateinit var bleScanner: BleScanner
        private set
    lateinit var bleTransport: BleThermostatTransport
        private set
    lateinit var awsClient: MicroAirAwsClient
        private set
    lateinit var cloudTransport: CloudMqttTransport
        private set
    lateinit var envSensorScanner: BtEnvSensorScanner
        private set
    lateinit var mobAdvertiser: MobBleAdvertiser
        private set
    lateinit var alertNotifier: ClimateAlertNotifier
        private set
    lateinit var arbiter: DualTransportArbiter
        private set

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    logger.i(LogCategory.BLE, "System Bluetooth state changed: OFF ($state)")
                    envSensorScanner.onBluetoothStateChanged(enabled = false)
                    mobAdvertiser.onBluetoothStateChanged(enabled = false)
                    arbiter.onBluetoothStateChanged()
                }
                BluetoothAdapter.STATE_ON -> {
                    logger.i(LogCategory.BLE, "System Bluetooth state changed: ON")
                    envSensorScanner.onBluetoothStateChanged(enabled = true)
                    val prefs = repository.preferences.value
                    val isAppForeground = ProcessLifecycleOwner.get().lifecycle.currentState
                        .isAtLeast(Lifecycle.State.STARTED)
                    if (isAppForeground && (prefs.assignedSensors.isNotEmpty() || prefs.mobConfig.enabled)) {
                        envSensorScanner.setAssignedSensorMacs(prefs.assignedSensors.map { it.mac })
                        envSensorScanner.startListening(highDuty = false)
                    }
                    mobAdvertiser.onBluetoothStateChanged(enabled = true)
                    arbiter.onBluetoothStateChanged()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        logger = ProtocolLogger(
            onEntry = { entry ->
                val line = "[${entry.category}] ${entry.message}"
                when (entry.severity) {
                    LogSeverity.DEBUG -> Log.d("EasyTouchOpen", line)
                    LogSeverity.INFO -> Log.i("EasyTouchOpen", line)
                    LogSeverity.WARN -> Log.w("EasyTouchOpen", line)
                    LogSeverity.ERROR -> Log.e("EasyTouchOpen", line)
                }
            },
        )
        vault = SecureVault(this)
        repository = ThermostatRepository(this)
        ensureMobNodeIdentity()
        bleScanner = BleScanner(this, logger)
        bleTransport = BleThermostatTransport(this, bleScanner, logger)
        awsClient = MicroAirAwsClient(logger)
        cloudTransport = CloudMqttTransport(logger)
        envSensorScanner = BtEnvSensorScanner(this, bleScanner, logger)
        envSensorScanner.setAssignedSensorMacs(repository.preferences.value.assignedSensors.map { it.mac })
        mobAdvertiser = MobBleAdvertiser(this, bleScanner, logger)
        alertNotifier = ClimateAlertNotifier(this)
        arbiter = DualTransportArbiter(
            scope = appScope,
            repository = repository,
            vault = vault,
            bleTransport = bleTransport,
            cloudTransport = cloudTransport,
            envSensorScanner = envSensorScanner,
            mobAdvertiser = mobAdvertiser,
            alertNotifier = alertNotifier,
            logger = logger,
            onStatusPublished = { _, _ ->
                EasyTouchWidgetProvider.requestWidgetRefresh(this)
            },
        )

        logger.i(LogCategory.APP, "EasyTouch Open initialized (SDK ${android.os.Build.VERSION.SDK_INT})")

        runCatching {
            ContextCompat.registerReceiver(
                this,
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure {
            logger.w(LogCategory.BLE, "Could not register Bluetooth state receiver: ${it.message}")
        }

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                arbiter.onAppForeground()
                val prefs = repository.preferences.value
                envSensorScanner.setAssignedSensorMacs(prefs.assignedSensors.map { it.mac })
                if (prefs.assignedSensors.isNotEmpty() || prefs.mobConfig.enabled) {
                    envSensorScanner.startListening(highDuty = false)
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                arbiter.onAppBackground()
                // Keep filtered low-power passive listener alive while MOB Primary holds BLE in
                // background so incoming HANDOFF_REQUEST beacons still wake/notify an AFK operator.
                val prefs = repository.preferences.value
                val keepMobListening = prefs.mobConfig.enabled && arbiter.isBleConnectedPrimary()
                if (keepMobListening) {
                    envSensorScanner.setAssignedSensorMacs(prefs.assignedSensors.map { it.mac })
                    envSensorScanner.startListening(highDuty = false)
                } else {
                    envSensorScanner.stopListening()
                }
            }
        })
    }

    private fun ensureMobNodeIdentity() {
        val cur = repository.preferences.value.mobConfig
        if (cur.operatorId24 == 0 || cur.operatorName.isBlank()) {
            val defaultName = android.os.Build.MODEL
                .replace("SM-", "")
                .replace(" ", "")
                .take(8)
                .ifBlank { "Op" }
            repository.updatePreferences { prefs ->
                prefs.copy(
                    mobConfig = prefs.mobConfig.copy(
                        operatorId24 = if (cur.operatorId24 == 0) MobCodec.generateOperatorId24() else cur.operatorId24,
                        operatorName = cur.operatorName.ifBlank { defaultName },
                    ),
                )
            }
        }
    }
}
