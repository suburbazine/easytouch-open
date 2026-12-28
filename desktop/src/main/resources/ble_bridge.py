#!/usr/bin/env python3
"""
EasyTouch Open — Cross-Platform Desktop BLE Bridge (Windows / macOS / Linux)
Speaks newline-delimited JSON over stdin/stdout using `bleak`.
Supports:
  1. Micro-Air EasyTouch RV GATT (00FF / BB01 / DD01 / EE01 / FF01)
  2. Passive BLE environment sensor advertisements (Aranet4, Aranet Radon, Govee,
     RuuviTag, BTHome v2, SwitchBot, ATC/PVVX, Inkbird) forwarded raw to Kotlin decoders.
"""

import asyncio
import json
import sys
import time
from typing import Optional

try:
    import bleak
    from bleak import BleakClient, BleakScanner
except ImportError:
    print(json.dumps({"event": "error", "code": "no_bleak", "message": "Install bleak: pip install bleak"}), flush=True)
    sys.exit(2)

SERVICE_UUID = "000000ff-0000-1000-8000-00805f9b34fb"
BB01_UUID = "0000bb01-0000-1000-8000-00805f9b34fb"
DD01_UUID = "0000dd01-0000-1000-8000-00805f9b34fb"
EE01_UUID = "0000ee01-0000-1000-8000-00805f9b34fb"
FF01_UUID = "0000ff01-0000-1000-8000-00805f9b34fb"


def emit(obj: dict) -> None:
    print(json.dumps(obj, separators=(",", ":")), flush=True)


class Bridge:
    def __init__(self) -> None:
        self.client: Optional[BleakClient] = None
        self.prefer_no_response: bool = False
        self.sensor_scanner: Optional[BleakScanner] = None
        self.last_adv_sent: dict[str, float] = {}

    async def handle_scan_thermostats(self, req_id: str, timeout: float = 6.0) -> None:
        found = await BleakScanner.discover(timeout=timeout, return_adv=True)
        devices = []
        for dev, adv in found.values():
            name = dev.name or adv.local_name or ""
            uuids = [u.lower() for u in (adv.service_uuids or [])]
            if "easytouch" in name.lower() or SERVICE_UUID in uuids:
                devices.append({
                    "mac": dev.address.upper(),
                    "name": name or f"EasyTouch ({dev.address})",
                    "rssi": adv.rssi if adv.rssi is not None else -100,
                })
        devices.sort(key=lambda d: d["rssi"], reverse=True)
        emit({"event": "thermostats", "id": req_id, "devices": devices})

    async def handle_connect(self, req_id: str, mac: str, passcode: str, prefer_no_response: bool) -> None:
        await self.handle_disconnect()
        self.prefer_no_response = bool(prefer_no_response)
        try:
            dev = await BleakScanner.find_device_by_address(mac, timeout=5.0)
            target = dev if dev is not None else mac
            client = BleakClient(target, timeout=12.0)
            await client.connect()
            self.client = client

            if passcode:
                try:
                    await client.write_gatt_char(DD01_UUID, passcode.encode("utf-8"), response=not self.prefer_no_response)
                except Exception:
                    self.prefer_no_response = True
                    await client.write_gatt_char(DD01_UUID, passcode.encode("utf-8"), response=False)
                await asyncio.sleep(0.25)
                try:
                    raw = await client.read_gatt_char(DD01_UUID)
                    reply = bytes(raw).decode("utf-8", errors="replace").strip()
                    if "Invalid" in reply:
                        await self.handle_disconnect()
                        emit({"event": "connect_result", "id": req_id, "ok": False, "auth_failed": True, "error": "Passcode rejected (Invalid)"})
                        return
                except Exception:
                    pass

            emit({"event": "connect_result", "id": req_id, "ok": True, "mtu": getattr(client, "mtu_size", 23), "no_response": self.prefer_no_response})
        except Exception as exc:
            await self.handle_disconnect()
            emit({"event": "connect_result", "id": req_id, "ok": False, "error": str(exc)})

    async def handle_exchange(self, req_id: str, payload_json: str, expect_rt: Optional[str], timeout: float = 6.0) -> None:
        if self.client is None or not self.client.is_connected:
            emit({"event": "exchange_result", "id": req_id, "ok": False, "error": "Not connected"})
            return
        data = payload_json.encode("utf-8")
        try:
            try:
                await self.client.write_gatt_char(EE01_UUID, data, response=not self.prefer_no_response)
            except Exception as write_exc:
                if not self.prefer_no_response:
                    self.prefer_no_response = True
                    await self.client.write_gatt_char(EE01_UUID, data, response=False)
                else:
                    raise write_exc

            deadline = time.monotonic() + timeout
            await asyncio.sleep(0.22)
            while time.monotonic() < deadline:
                raw = await self.client.read_gatt_char(FF01_UUID)
                text = bytes(raw).decode("utf-8", errors="replace").strip()
                if text.startswith("{"):
                    try:
                        parsed = json.loads(text)
                        rt = parsed.get("RT")
                        if "Invalid" in parsed and "Sent_type" in parsed:
                            emit({"event": "exchange_result", "id": req_id, "ok": True, "payload": text, "no_response": self.prefer_no_response})
                            return
                        if expect_rt is None or rt == expect_rt or (expect_rt == "Status" and "Z_sts" in parsed):
                            emit({"event": "exchange_result", "id": req_id, "ok": True, "payload": text, "no_response": self.prefer_no_response})
                            return
                    except Exception:
                        pass
                await asyncio.sleep(0.28)
            emit({"event": "exchange_result", "id": req_id, "ok": False, "error": "Timeout awaiting response"})
        except Exception as exc:
            emit({"event": "exchange_result", "id": req_id, "ok": False, "error": str(exc)})

    async def handle_disconnect(self) -> None:
        if self.client is not None:
            c, self.client = self.client, None
            try:
                if c.is_connected:
                    await c.disconnect()
            except Exception:
                pass

    async def handle_start_sensor_scan(self) -> None:
        if self.sensor_scanner is not None:
            return

        def on_adv(device, adv) -> None:
            if not adv.manufacturer_data and not adv.service_data:
                return
            mac = device.address.upper()
            now = time.monotonic()
            if now - self.last_adv_sent.get(mac, 0.0) < 2.0:
                return
            self.last_adv_sent[mac] = now
            mfg = {str(k): bytes(v).hex() for k, v in (adv.manufacturer_data or {}).items()}
            svc = {}
            for uuid_str, raw_bytes in (adv.service_data or {}).items():
                parts = uuid_str.lower().split("-")
                if parts and len(parts[0]) == 8:
                    try:
                        short_id = int(parts[0][4:8], 16)
                        svc[str(short_id)] = bytes(raw_bytes).hex()
                    except ValueError:
                        pass
            emit({
                "event": "ble_adv",
                "mac": mac,
                "name": device.name or adv.local_name or "",
                "rssi": adv.rssi if adv.rssi is not None else -100,
                "mfg": mfg,
                "svc": svc,
            })

        try:
            self.sensor_scanner = BleakScanner(detection_callback=on_adv)
            await self.sensor_scanner.start()
            emit({"event": "sensor_scan", "active": True})
        except Exception as exc:
            self.sensor_scanner = None
            emit({"event": "sensor_scan", "active": False, "error": str(exc)})

    async def handle_stop_sensor_scan(self) -> None:
        if self.sensor_scanner is not None:
            s, self.sensor_scanner = self.sensor_scanner, None
            try:
                await s.stop()
            except Exception:
                pass
        emit({"event": "sensor_scan", "active": False})

    async def run(self) -> None:
        emit({"event": "ready", "bleak_version": getattr(bleak, "__version__", "unknown")})
        loop = asyncio.get_running_loop()
        while True:
            line = await loop.run_in_executor(None, sys.stdin.readline)
            if not line:
                break
            line = line.strip()
            if not line:
                continue
            try:
                req = json.loads(line)
            except Exception:
                continue
            cmd = req.get("cmd")
            req_id = str(req.get("id", ""))
            if cmd == "ping":
                emit({"event": "pong", "id": req_id})
            elif cmd == "scan_thermostats":
                await self.handle_scan_thermostats(req_id, float(req.get("timeout", 6.0)))
            elif cmd == "connect":
                await self.handle_connect(
                    req_id,
                    str(req.get("mac", "")),
                    str(req.get("passcode", "")),
                    bool(req.get("prefer_no_response", False)),
                )
            elif cmd == "exchange":
                await self.handle_exchange(
                    req_id,
                    str(req.get("json", "")),
                    req.get("expect_rt"),
                    float(req.get("timeout", 6.0)),
                )
            elif cmd == "disconnect":
                await self.handle_disconnect()
                emit({"event": "disconnected", "id": req_id})
            elif cmd == "start_sensor_scan":
                await self.handle_start_sensor_scan()
            elif cmd == "stop_sensor_scan":
                await self.handle_stop_sensor_scan()
            elif cmd == "quit":
                break
        await self.handle_stop_sensor_scan()
        await self.handle_disconnect()


if __name__ == "__main__":
    asyncio.run(Bridge().run())
