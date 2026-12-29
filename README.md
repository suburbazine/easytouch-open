# EasyTouch Open

An open-source, local-first **Android, macOS, Linux, and Windows** controller for **Micro-Air EasyTouch RV** thermostats.

Built from the ground up to fix flaky Bluetooth connections, eliminate slow cloud re-logins, and add advanced RV climate telemetry, accurate furnace fuel labeling, and passive Bluetooth environment sensor regulation (including **Aranet4 CO₂** and **Aranet Radon**).

> **Disclaimer:** EasyTouch Open is an independent, community-built MIT-licensed project and is not affiliated with, endorsed by, or supported by Micro-Air, Inc.

---

## Key Features

- **Local-First Bluetooth LE (BLE) + Seamless AWS Cloud Fallback**
  - **Android:** Native serialized BLE GATT state machine (`000000FF` service, `DD01` auth, `EE01`/`FF01` JSON, `BB01` fast status, MTU 517, `status=133`/`19` recovery, and polite BLE slot release when backgrounded so other devices in the RV aren't locked out).
  - **Desktop (macOS / Linux / Windows):** Native mutual-TLS AWS IoT MQTT out of the box, plus optional local BLE thermostat & passive sensor scanning via Python 3 + [`bleak`](https://github.com/hbldh/bleak) (`pip install bleak`).
  - **Persistent mTLS Cloud Auth:** One-time Micro-Air Cognito SRP sign-in mints and encrypts a persistent AWS IoT client certificate locally (Android Keystore on Android, AES-256-GCM `~/.easytouch-open/vault.bin` on Desktop) — no repeated Cognito logins or orphaned certificates on every launch.
  - **Multi-Operator Beacon (MOB Mode):** Pure local BLE cooperation (zero Wi-Fi/cloud required) for sharing EasyTouch's single BLE slot across multiple phones/tablets. The active Primary operator broadcasts a compact `PRIMARY_LEASE` beacon (`0xE570`); another operator can tap **Take Control** to send a `HANDOFF_REQUEST` that pops a high-priority **Stay Primary / Yield Now** alert on the current Primary and automatically hands over BLE control if the Primary is AFK past the configured timeout (5–60s).
- **Accurate Furnace Fuel Labeling**
  - Customize default and per-zone auxiliary heating as **Propane**, **Diesel**, or **Electric** paired with **Forced-Air Furnace** or **Hydronic (Aqua-Hot / Oasis)** instead of coarse `Gas` / `Aqua` labels.
- **Roof-Unit Telemetry, OAT Airflow Guard & Automatic Heat-Source Changeover**
  - Inspect raw & decoded `CFG` (`MAV`, `SPL`, `FA` fan capability bitmasks) and `ExtraData` (outdoor air temp, inside/outside coil temps, supply voltage, defrost & lockout flags).
  - Real-time observed cut-in/cut-out **hysteresis** and cycle runtime tracker.
  - **Wall/Roof OAT Airflow Freshness Guard & Per-Zone Fan Sweep:** Because wired/rooftop OAT sensors trap stagnant solar-soaked or cold air while idle, EasyTouch Open tracks per-zone airflow qualification (`minAirflowSeconds` & freshness TTL), refuses to trip Heat Pump ↔ Furnace changeover or dynamic hysteresis on stagnant OAT readings, prioritizes shaded BT Exterior sensors when present, and offers manual or optional periodic Fan-Only sweeps that automatically restore each zone's prior mode.
  - Outdoor-temperature **Heat Pump ↔ Furnace** automatic changeover with cutoff temperature, asymmetric return hysteresis, and minimum dwell protection.
- **Passive BLE Environment Sensors & Closed-Loop Virtual Zone Control**
  - Listen passively (no pairing required) to **Aranet4 CO₂**, **Aranet Radon (`Rn1`/`Rn+`)**, **Aranet2**, Govee, RuuviTag, BTHome v2 (Shelly BLU), SwitchBot, Xiaomi ATC/PVVX, and Inkbird sensors.
  - *(For Aranet sensors, enable **Smart Home integration** inside the official Aranet Home app so readings are included in BLE advertisements.)*
  - Assign sensors as **Zone Control**, **Exterior / Ambient**, or **Monitor Only** to enable:
    - **Effective Temperature Regulation** (humidity-compensated comfort target)
    - **Exterior-Based Dynamic Hysteresis** (wider gap in mild weather to reduce short-cycling; tighter gap under heavy solar/winter load)
    - **Dynamic Cooling Fan Staging** (modulates roof blower speed based on thermal error and humidity)
    - **Runaway, Drift, Freeze/Overheat, Humidity, CO₂, and Radon Alerts** with automatic wall-thermostat fallback if a BT sensor goes stale.

---

## Downloads

Grab signed binaries for your platform from the [GitHub Releases](https://github.com/suburbazine/easytouch-open/releases) page:

| Platform | Artifacts | Notes |
| --- | --- | --- |
| **Android** (API 26+) | `EasyTouchOpen-vX.Y.Z-android-release.apk`<br>`EasyTouchOpen-vX.Y.Z-android-release.aab` | Signed release APK/AAB; native BLE + Cloud + Widgets + QS Tile |
| **Windows x64** | `EasyTouchOpen-vX.Y.Z-windows-x64-Setup.exe`<br>`EasyTouchOpen-vX.Y.Z-windows-x64.zip` | Authenticode-signed (`Xtremission LLC`) via Azure Artifact Signing |
| **macOS Apple Silicon (`arm64`)** | `EasyTouchOpen-vX.Y.Z-macos-arm64.dmg`<br>`EasyTouchOpen-vX.Y.Z-macos-arm64.zip` | Ad-hoc signed; right-click → Open on first launch if Gatekeeper prompts |
| **Linux x64** | `EasyTouchOpen-vX.Y.Z-linux-x64.deb`<br>`EasyTouchOpen-vX.Y.Z-linux-x64.tar.gz` | Self-contained JRE bundle |

### Optional Local BLE on Desktop (macOS / Linux / Windows)

Desktop builds connect over Micro-Air's AWS IoT Cloud immediately with zero extra setup. To also enable direct local BLE thermostat control and passive BLE sensor scanning (Aranet, Govee, Ruuvi, BTHome, etc.) on desktop:

```bash
pip install bleak
```

Restart EasyTouch Open and it will automatically detect `bleak` via its bundled `ble_bridge.py` helper.

---

## Supported EasyTouch RV Models

Supports unified-protocol EasyTouch RV models (`REV > 1.0.5.99`), including:
- **347** (GE), **350** (Dometic CCC2), **351** (Dometic Single-Zone), **352 / 359** (Dometic), **353** (Furrion), **354 / 355 / 356** (Coleman), **357** (Dometic CCC1), and **358** (Atwood).

---

## Building from Source

Requires **JDK 17** and (for Android) the **Android SDK** (`compileSdk 36`).

```bash
# Run all shared protocol, sensor, and Android unit tests
./gradlew :shared:test :app:testDebugUnitTest

# Build Android debug APK
./gradlew :app:assembleDebug

# Run Compose Multiplatform Desktop app locally
./gradlew :desktop:run

# Build native desktop distributable for the current OS
./gradlew :desktop:createDistributable
```

### Architecture

- `:shared` — Pure Kotlin/JVM library containing the EasyTouch JSON codec, fan/mode bitfield encoders, Cognito SRP + SigV4 + persistent AWS IoT mTLS MQTT client, furnace fuel profiles, cycle telemetry tracker, auto heat changeover, passive BLE sensor decoders, virtual zone controller, and drift/air-quality monitor.
- `:app` — Android app (Jetpack Compose Material 3, native Android BLE GATT & passive scanner, Android Keystore vault, notification alerts, Home Widget, Quick Settings Tile).
- `:desktop` — Compose Multiplatform Desktop app for macOS, Linux, and Windows (AES-256-GCM local vault, native AWS IoT MQTT, optional Python/Bleak BLE helper).

---

## Verifying Release Signatures

See [docs/RELEASING.md](docs/RELEASING.md) for Authenticode (`Get-AuthenticodeSignature`), Android `apksigner`, and `SHA256SUMS.txt` verification instructions.

## License

Licensed under the [MIT License](LICENSE).
