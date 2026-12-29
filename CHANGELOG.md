# Changelog

All notable changes to **EasyTouch Open** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.1.0] - 2026-12-29

### Added
- **Multi-Operator Beacon (MOB Mode):** Cooperative pure-BLE sharing of EasyTouch's single BLE central slot across multiple phones/tablets with zero Wi-Fi or cloud required. Active Primary operators broadcast a 20-byte `PRIMARY_LEASE` beacon (`0xE570`, isolated per-RV via 24-bit FNV-1a thermostat hash); Secondary operators can request control (`HANDOFF_REQUEST`), alerting the Primary via a high-priority lock-screen **Stay Primary / Yield Now** notification and automatically assuming Primary control if the Primary operator is AFK past the configured timeout (5–60s). Includes passive `MOB Primary` badge visibility on Desktop.
- **Per-Zone Wall/Roof OAT Airflow Freshness Guard & Fan Sweep:** Tracks per-zone airflow across wired/rooftop OAT sensors so stagnant solar-soaked or cold-pocket readings never trip Heat Pump ↔ Furnace changeover or exterior hysteresis; prioritizes shaded BT Exterior sensors when present and adds safe idle-zone manual or periodic Fan-Only sweeps that automatically restore each zone's prior mode and fan registers without interrupting active heating/cooling cycles.
- **Anti-Short-Cycle Dwell & BT Sensor Startup Warmup Grace:** Added configurable `minCycleOnMinutes` / `minCycleOffMinutes` dwell protection, steady 4°F wall-SP heating/cooling cushion without mid-cycle setpoint thrashing, active-cycle protection during polite background BLE release, and a 60-second startup/foreground BT sensor warmup grace so passive BLE sensors (e.g. Aranet) never prematurely drop active cycles on launch.
- **Android `logcat` Protocol Telemetry Mirroring:** Mirrors `ProtocolLogger` events under tag `EasyTouchOpen` (with hardened JSON/AWS/email credential redaction) for instant field diagnostics.

### Fixed
- **Full-Stack Concurrency, BLE GATT & State-Machine Hardening:**
  - Fixed lost-update race on `activeRoute` in `DualTransportArbiter` that could silently drop BLE commands (including Master Power ON) after connect; serialized all supervisor lifecycle transitions (`lifecycleMutex`, `cancelAndJoin`, coroutine `isActive`), properly disconnecting BLE/Cloud on mode switches (`CLOUD_ONLY` / `BLE_ONLY`), thermostat switches, and `AUTO` BLE takeover.
  - Eliminated `BleThermostatTransport` swallowed `CancellationException` GATT handle leaks, stale callback races, clean-disconnect misclassification, `sessionMutex`/`opMutex` collisions, and `connect()` succeeding on mid-auth drops.
  - Rewrote `CommandCoalescer` with a non-cancelling serialized drain loop, `inFlightByZone` optimistic overlay, and post-dispatch settle window so rapid adjustments never cancel in-flight writes or snap back.
  - Hardened `CloudMqttTransport` (`ioMutex`, identity-checked waiter cleanup, off-callback-thread resubscribe, atomic session teardown, fast-fail on `INVALID`).
  - Synchronized `VirtualZoneController`, `ZoneDriftMonitor`, and `AutoHeatSourceController`; fixed `systemPower == false` gating, Cool↔Heat `coerceIn` bounds crash, wrong-mode `Min-On` flips, multi-zone alert dismissal isolation, `lastOrNull` thermal runaway window, and `ModeCategory.AUTO` drift alerts.
  - Hardened `SecureVault` and `ThermostatRepository` with `AtomicFile` + in-memory cache (preventing transient Keystore-error wipes) and debounced background status persistence; migrated `MobBleAdvertiser` to `AdvertisingSetCallback` and added hardware `ScanFilter`s + Bluetooth state-change recovery.
- **EasyTouch 350 Protocol & Fan Register Parity:**
  - Gated `PRM[2]` cloud weather strictly on `cloudConnected == true` so offline thermostats use real per-zone OAT instead of frozen cached weather.
  - Fixed EasyTouch 350 Heat Pump (`Mode 5`) → `eleFan`, `Mode 3` / `Mode 13` → `gasFan`, and synchronized secondary heat-fan registers (`autoFan` + `gasFan`/`eleFan`) in Auto modes.
- **Android UI, Widgets & Cross-Platform Desktop:**
  - Eliminated slider drag disk-write storms across all 32 Android/Desktop sliders (committing only on `onValueChangeFinished`), replaced snackbar `StateFlow` with a buffered `Channel`, preserved MOB listening when leaving `SensorsScreen`, throttled Diagnostics polling to `RESUMED` + `ROOF_UNITS`, and hardened Android Widget (`goAsync()`, unexported custom actions, virtual/bounds awareness) & Quick Settings Tile (active zone + live updates).
  - Fixed Windows NTFS silent save loss in `DesktopStorage` (`Files.move(..., REPLACE_EXISTING)` + atomic vault/key writes), paused `sensor_scanner` around `scan_thermostats`/`connect` in `ble_bridge.py` (fixing Linux BlueZ concurrent-scanner crashes), added `FF01` notifications + `disconnected_callback` + stderr draining + `opMutex`, and serialized Desktop reconnects & smart evaluations.

## [1.0.0] - 2026-12-28

### Added
- **Cross-Platform Release (`:shared`, `:app`, `:desktop`):** Native Android app (Jetpack Compose Material 3) plus macOS, Linux, and Windows desktop apps (Compose Multiplatform Desktop) sharing a unified Kotlin core.
- **Local-First BLE & Persistent AWS IoT Cloud Transport:**
  - Serialized Android BLE GATT state machine (`000000FF` service, `DD01` passcode auth with automatic `status=19` recovery, `EE01`/`FF01` JSON exchange, `BB01` fast status, MTU 517, and polite foreground/background release).
  - Persistent mutual-TLS AWS IoT MQTT v3.1.1 cloud client (`Cognito USER_SRP_AUTH` across current/legacy pools → Identity Federation → DynamoDB `User_Accounts` → one-time `CreateKeysAndCertificate` stored in hardware-backed Android Keystore / AES-256-GCM desktop vault).
  - Optional cross-platform desktop local BLE & passive sensor helper (`ble_bridge.py` via `bleak`) with zero-config Cloud fallback.
- **Command Coalescing & Optimistic UI:** Debounced rapid setpoint/mode adjustments into single `Change` JSON frames with optimistic UI overlays and post-write settle suppression.
- **Furnace Fuel Type Customization:** Per-thermostat and per-zone fuel profiles (`Propane`, `Diesel`, `Electric`) and system styles (`Forced-Air Furnace`, `Hydronic (Aqua-Hot / Oasis)`), replacing generic `Gas`/`Aqua` labels everywhere.
- **Roof-Unit Telemetry & Auto Heat-Source Changeover:**
  - Live `CFG` (`MAV`, `SPL`, `FA`) and `ExtraData` diagnostics (`OAT`, inside/outside coil temps, faceplate/room sensors, supply voltage, defrost/lockout flags).
  - Observed cool/heat cut-in/cut-out hysteresis and runtime cycle telemetry tracker.
  - Outdoor-temperature Heat Pump ↔ Furnace automatic changeover controller with configurable cutoff, asymmetric return hysteresis, and minimum dwell lock.
- **Passive BLE Environment Sensors & Virtual Zone Control:**
  - Zero-pairing passive decoders for **Aranet4 CO₂**, **Aranet Radon (`Rn1`/`Rn+`)**, **Aranet2**, Govee, RuuviTag, BTHome v2 (Shelly BLU), SwitchBot, Xiaomi ATC/PVVX, and Inkbird.
  - Closed-loop Virtual Zone Controller with humidity-adjusted Effective Temperature, exterior-based dynamic hysteresis, dynamic cooling fan staging, bounded wall setpoint clamping, and automatic stale-sensor fallback.
  - Zone Drift, Thermal Runaway, Freeze/Overheat, High Humidity, CO₂ (ppm), and Radon (`pCi/L` / `Bq/m³`) alert monitor.
- **Android Widgets & Quick Settings Tile:** Home-screen widget and Quick Settings tile for instant RV climate status.
