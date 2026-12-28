# Changelog

All notable changes to **EasyTouch Open** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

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
