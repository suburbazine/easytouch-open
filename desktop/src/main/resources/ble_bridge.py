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
import threading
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

ADV_TTL_SEC = 1800.0  # 30 minutes
ADV_MAX_ENTRIES = 500
NOTIFY_MAX_BUFFER_BYTES = 16384

_emit_lock = threading.Lock()


def emit(obj: dict) -> None:
    line = json.dumps(obj, separators=(",", ":"))
    with _emit_lock:
        sys.stdout.write(line + "\n")
        sys.stdout.flush()


def _extract_response_zone(parsed: dict, expect_rt: Optional[str]) -> Optional[int]:
    if expect_rt == "Config":
        cfg = parsed.get("CFG")
        if isinstance(cfg, str):
            try:
                cfg = json.loads(cfg)
            except Exception:
                cfg = None
        if isinstance(cfg, dict) and "Zone" in cfg:
            try:
                return int(cfg["Zone"])
            except Exception:
                return None
        if "Zone" in parsed:
            try:
                return int(parsed["Zone"])
            except Exception:
                return None
    elif expect_rt == "ExtraData":
        if "Zone" in parsed:
            try:
                return int(parsed["Zone"])
            except Exception:
                return None
    return None


class Bridge:
    def __init__(self) -> None:
        self.client: Optional[BleakClient] = None
        self.prefer_no_response: bool = False
        self.sensor_scanner: Optional[BleakScanner] = None
        self.sensor_scan_wanted: bool = False
        self.last_adv_sent: dict[str, float] = {}
        self._adv_lock = threading.Lock()
        self._last_adv_prune: float = 0.0
        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._ff01_notify_enabled: bool = False
        self._notify_buf = bytearray()
        self._notify_future: Optional[asyncio.Future] = None

    def _cancel_notify_waiter(self) -> None:
        self._notify_buf.clear()
        fut, self._notify_future = self._notify_future, None
        if fut is not None and not fut.done():
            fut.cancel()

    def _on_client_disconnected(self, client: BleakClient) -> None:
        if self.client is client:
            self.client = None
            self._ff01_notify_enabled = False
            if self._loop is not None:
                try:
                    self._loop.call_soon_threadsafe(self._cancel_notify_waiter)
                except Exception:
                    pass
            emit({"event": "disconnected"})

    def _on_ff01_notify(self, _sender, data: bytearray) -> None:
        if self._loop is None:
            return
        chunk = bytes(data)
        try:
            self._loop.call_soon_threadsafe(self._handle_notify_chunk_on_loop, chunk)
        except Exception:
            pass

    def _handle_notify_chunk_on_loop(self, chunk: bytes) -> None:
        self._notify_buf.extend(chunk)
        text = self._notify_buf.decode("utf-8", errors="replace").strip(" \t\r\n\x00")
        if text.startswith("{"):
            try:
                parsed = json.loads(text)
            except Exception:
                if len(self._notify_buf) > NOTIFY_MAX_BUFFER_BYTES:
                    self._notify_buf.clear()
                return
            self._notify_buf.clear()
            if isinstance(parsed, dict):
                fut = self._notify_future
                if fut is not None and not fut.done():
                    fut.set_result(text)
        elif len(self._notify_buf) > NOTIFY_MAX_BUFFER_BYTES:
            self._notify_buf.clear()

    def _on_adv(self, device, adv) -> None:
        if not adv.manufacturer_data and not adv.service_data:
            return
        mac = device.address.upper()
        now = time.monotonic()
        with self._adv_lock:
            if now - self.last_adv_sent.get(mac, 0.0) < 2.0:
                return
            self.last_adv_sent[mac] = now
            if len(self.last_adv_sent) > ADV_MAX_ENTRIES or (now - self._last_adv_prune) > 60.0:
                self._last_adv_prune = now
                cutoff = now - ADV_TTL_SEC
                stale = [k for k, ts in self.last_adv_sent.items() if ts < cutoff]
                for k in stale:
                    self.last_adv_sent.pop(k, None)
                if len(self.last_adv_sent) > ADV_MAX_ENTRIES:
                    overflow = len(self.last_adv_sent) - ADV_MAX_ENTRIES
                    by_age = sorted(self.last_adv_sent.items(), key=lambda kv: kv[1])
                    for k, _ in by_age[:overflow]:
                        self.last_adv_sent.pop(k, None)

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

    async def _pause_sensor_scanner(self) -> bool:
        if self.sensor_scanner is None:
            return False
        s, self.sensor_scanner = self.sensor_scanner, None
        try:
            await s.stop()
        except Exception:
            pass
        await asyncio.sleep(0.15)
        return True

    async def _resume_sensor_scanner(self, was_active: bool) -> None:
        if not was_active or not self.sensor_scan_wanted or self.sensor_scanner is not None:
            return
        try:
            scanner = BleakScanner(detection_callback=self._on_adv)
            await scanner.start()
            self.sensor_scanner = scanner
        except Exception as exc:
            self.sensor_scanner = None
            emit({"event": "sensor_scan", "active": False, "error": str(exc)})

    async def handle_scan_thermostats(self, req_id: str, timeout: float = 6.0) -> None:
        was_scanning = await self._pause_sensor_scanner()
        try:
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
            emit({"event": "thermostats", "id": req_id, "ok": True, "devices": devices})
        except Exception as exc:
            emit({"event": "thermostats", "id": req_id, "ok": False, "devices": [], "error": str(exc)})
        finally:
            await self._resume_sensor_scanner(was_scanning)

    async def handle_connect(self, req_id: str, mac: str, passcode: str, prefer_no_response: bool) -> None:
        await self.handle_disconnect()
        self.prefer_no_response = bool(prefer_no_response)
        was_scanning = await self._pause_sensor_scanner()
        try:
            dev = await BleakScanner.find_device_by_address(mac, timeout=5.0)
            target = dev if dev is not None else mac
            client = BleakClient(target, timeout=12.0, disconnected_callback=self._on_client_disconnected)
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
                    reply = bytes(raw).decode("utf-8", errors="replace").strip(" \t\r\n\x00")
                    if "Invalid" in reply:
                        await self.handle_disconnect()
                        emit({"event": "connect_result", "id": req_id, "ok": False, "auth_failed": True, "error": "Passcode rejected (Invalid)"})
                        return
                except Exception:
                    pass

            # Subscribe to FF01 notifications when supported by firmware
            self._ff01_notify_enabled = False
            self._notify_buf.clear()
            try:
                await client.start_notify(FF01_UUID, self._on_ff01_notify)
                self._ff01_notify_enabled = True
            except Exception:
                self._ff01_notify_enabled = False

            emit({
                "event": "connect_result",
                "id": req_id,
                "ok": True,
                "mtu": getattr(client, "mtu_size", 23),
                "no_response": self.prefer_no_response,
                "notify": self._ff01_notify_enabled,
            })
        except Exception as exc:
            await self.handle_disconnect()
            emit({"event": "connect_result", "id": req_id, "ok": False, "error": str(exc)})
        finally:
            await self._resume_sensor_scanner(was_scanning)

    async def handle_exchange(self, req_id: str, payload_json: str, expect_rt: Optional[str], timeout: float = 6.0) -> None:
        if self.client is None or not self.client.is_connected:
            if self.client is not None:
                await self.handle_disconnect()
                emit({"event": "disconnected"})
            emit({"event": "exchange_result", "id": req_id, "ok": False, "error": "Not connected"})
            return

        req_zone: Optional[int] = None
        try:
            req_obj = json.loads(payload_json)
            if isinstance(req_obj, dict) and "Zone" in req_obj:
                req_zone = int(req_obj["Zone"])
        except Exception:
            req_zone = None

        data = payload_json.encode("utf-8")
        try:
            # Snapshot pre-write FF01 contents so read-poll fallback rejects stale cached replies
            pre_write_text: Optional[str] = None
            try:
                pre_raw = await self.client.read_gatt_char(FF01_UUID)
                pre_write_text = bytes(pre_raw).decode("utf-8", errors="replace").strip(" \t\r\n\x00")
            except Exception:
                pre_write_text = None

            self._notify_buf.clear()
            if self._ff01_notify_enabled and self._loop is not None:
                self._notify_future = self._loop.create_future()
            else:
                self._notify_future = None

            try:
                await self.client.write_gatt_char(EE01_UUID, data, response=not self.prefer_no_response)
            except Exception as write_exc:
                if not self.prefer_no_response:
                    self.prefer_no_response = True
                    await self.client.write_gatt_char(EE01_UUID, data, response=False)
                else:
                    raise write_exc

            write_done_at = time.monotonic()
            deadline = write_done_at + timeout
            allow_same_after = write_done_at + 0.9

            def response_matches(text: str, from_notify: bool) -> bool:
                if not text.startswith("{"):
                    return False
                try:
                    parsed = json.loads(text)
                except Exception:
                    return False
                if not isinstance(parsed, dict):
                    return False

                if "Invalid" in parsed and "Sent_type" in parsed:
                    if from_notify or pre_write_text is None or text != pre_write_text or time.monotonic() >= allow_same_after:
                        return True
                    return False

                rt = parsed.get("RT")
                rt_ok = (
                    expect_rt is None
                    or rt == expect_rt
                    or (expect_rt == "Status" and "Z_sts" in parsed)
                    or (expect_rt == "OK" and rt == "Status" and (from_notify or (pre_write_text is not None and text != pre_write_text)))
                )
                if not rt_ok:
                    return False

                if expect_rt in ("Config", "ExtraData") and req_zone is not None:
                    resp_zone = _extract_response_zone(parsed, expect_rt)
                    if resp_zone is not None and resp_zone != req_zone:
                        return False

                if not from_notify and pre_write_text is not None and text == pre_write_text:
                    if time.monotonic() < allow_same_after:
                        return False

                return True

            # Fast path: await FF01 notification when enabled
            if self._ff01_notify_enabled and self._loop is not None:
                notify_deadline = min(deadline, write_done_at + 1.8)
                while time.monotonic() < notify_deadline:
                    fut = self._notify_future
                    if fut is None:
                        break
                    rem = notify_deadline - time.monotonic()
                    if rem <= 0:
                        break
                    try:
                        notified_text = await asyncio.wait_for(fut, timeout=rem)
                    except (asyncio.TimeoutError, asyncio.CancelledError):
                        break
                    if response_matches(notified_text, from_notify=True):
                        self._notify_future = None
                        emit({"event": "exchange_result", "id": req_id, "ok": True, "payload": notified_text, "no_response": self.prefer_no_response})
                        return
                    self._notify_future = self._loop.create_future()
                self._notify_future = None

            # Read-poll fallback (for read-only firmware or if notification missed)
            if time.monotonic() - write_done_at < 0.22:
                await asyncio.sleep(0.22 - (time.monotonic() - write_done_at))

            while time.monotonic() < deadline:
                if self.client is None or not self.client.is_connected:
                    raise RuntimeError("BLE link disconnected during exchange")
                raw = await self.client.read_gatt_char(FF01_UUID)
                text = bytes(raw).decode("utf-8", errors="replace").strip(" \t\r\n\x00")
                if response_matches(text, from_notify=False):
                    emit({"event": "exchange_result", "id": req_id, "ok": True, "payload": text, "no_response": self.prefer_no_response})
                    return
                await asyncio.sleep(0.25)

            emit({"event": "exchange_result", "id": req_id, "ok": False, "error": "Timeout awaiting response"})
        except Exception as exc:
            self._cancel_notify_waiter()
            await self.handle_disconnect()
            emit({"event": "disconnected"})
            emit({"event": "exchange_result", "id": req_id, "ok": False, "error": str(exc)})

    async def handle_disconnect(self) -> None:
        c, self.client = self.client, None
        self._ff01_notify_enabled = False
        self._cancel_notify_waiter()
        if c is not None:
            try:
                if c.is_connected:
                    try:
                        await c.stop_notify(FF01_UUID)
                    except Exception:
                        pass
                    await c.disconnect()
            except Exception:
                pass

    async def handle_start_sensor_scan(self, req_id: str) -> None:
        self.sensor_scan_wanted = True
        if self.sensor_scanner is not None:
            emit({"event": "sensor_scan", "id": req_id, "ok": True, "active": True})
            return

        try:
            scanner = BleakScanner(detection_callback=self._on_adv)
            await scanner.start()
            self.sensor_scanner = scanner
            emit({"event": "sensor_scan", "id": req_id, "ok": True, "active": True})
        except Exception as exc:
            self.sensor_scanner = None
            self.sensor_scan_wanted = False
            emit({"event": "sensor_scan", "id": req_id, "ok": False, "active": False, "error": str(exc)})

    async def handle_stop_sensor_scan(self, req_id: str = "") -> None:
        self.sensor_scan_wanted = False
        if self.sensor_scanner is not None:
            s, self.sensor_scanner = self.sensor_scanner, None
            try:
                await s.stop()
            except Exception:
                pass
        payload = {"event": "sensor_scan", "ok": True, "active": False}
        if req_id:
            payload["id"] = req_id
        emit(payload)

    async def run(self) -> None:
        self._loop = asyncio.get_running_loop()
        emit({"event": "ready", "bleak_version": getattr(bleak, "__version__", "unknown")})
        while True:
            line = await self._loop.run_in_executor(None, sys.stdin.readline)
            if not line:
                break
            line = line.strip()
            if not line:
                continue
            try:
                req = json.loads(line)
            except Exception:
                continue
            if not isinstance(req, dict):
                continue
            cmd = req.get("cmd")
            req_id = str(req.get("id", ""))
            try:
                if cmd == "ping":
                    emit({"event": "pong", "id": req_id, "ok": True})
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
                    emit({"event": "disconnected", "id": req_id, "ok": True})
                elif cmd == "start_sensor_scan":
                    await self.handle_start_sensor_scan(req_id)
                elif cmd == "stop_sensor_scan":
                    await self.handle_stop_sensor_scan(req_id)
                elif cmd == "quit":
                    break
                else:
                    emit({"event": "error_result", "id": req_id, "ok": False, "error": f"Unknown command: {cmd}"})
            except Exception as exc:
                emit({"event": "error_result", "id": req_id, "ok": False, "error": str(exc)})
        await self.handle_stop_sensor_scan()
        await self.handle_disconnect()


if __name__ == "__main__":
    asyncio.run(Bridge().run())
