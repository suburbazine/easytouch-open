package dev.easytouch.rv

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.easytouch.rv.ble.BleScanner
import dev.easytouch.rv.ble.BleThermostatTransport
import dev.easytouch.rv.cloud.CloudMqttTransport
import dev.easytouch.rv.cloud.MicroAirAwsClient
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.data.SecureVault
import dev.easytouch.rv.data.ThermostatRepository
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
    lateinit var alertNotifier: ClimateAlertNotifier
        private set
    lateinit var arbiter: DualTransportArbiter
        private set

    override fun onCreate() {
        super.onCreate()
        logger = ProtocolLogger()
        vault = SecureVault(this)
        repository = ThermostatRepository(this)
        bleScanner = BleScanner(this, logger)
        bleTransport = BleThermostatTransport(this, bleScanner, logger)
        awsClient = MicroAirAwsClient(logger)
        cloudTransport = CloudMqttTransport(logger)
        envSensorScanner = BtEnvSensorScanner(this, bleScanner, logger)
        alertNotifier = ClimateAlertNotifier(this)
        arbiter = DualTransportArbiter(
            scope = appScope,
            repository = repository,
            vault = vault,
            bleTransport = bleTransport,
            cloudTransport = cloudTransport,
            envSensorScanner = envSensorScanner,
            alertNotifier = alertNotifier,
            logger = logger,
            onStatusPublished = { _, _ ->
                EasyTouchWidgetProvider.requestWidgetRefresh(this)
            },
        )

        logger.i(LogCategory.APP, "EasyTouch Open initialized (SDK ${android.os.Build.VERSION.SDK_INT})")

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                arbiter.onAppForeground()
                if (repository.preferences.value.assignedSensors.isNotEmpty()) {
                    envSensorScanner.startListening(highDuty = false)
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                arbiter.onAppBackground()
                envSensorScanner.stopListening()
            }
        })
    }
}
