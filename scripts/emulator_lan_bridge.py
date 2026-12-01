#!/usr/bin/env python3
"""
Self-healing LAN-to-Android-Emulator bridge for live IMNO testing.

Fixes the root causes of flaky phone/glasses <-> emulator connections:
1. Auto-maintains `adb -s <emulator> forward tcp:18080 tcp:8080` whenever adb drops it
   (e.g., after USB attach/detach, APK reinstalls, or emulator idle/wake).
2. Dynamically resolves the Mac's active LAN IP & broadcast address so IP changes never stale.
3. Probes upstream emulator health (`GET /discover` on 127.0.0.1:18080) and self-heals the forward
   on-demand before accepting/advertising, instead of accepting and dropping sockets silently.
4. Responds to UDP :8081 `IMNO_DISCOVER` probes AND emits periodic UDP beacons every 2s.
5. Registers macOS Bonjour/mDNS `_imno-glasses._tcp.` (`dns-sd`) pointing to the real Mac LAN IP
   and bridge port so NSD resolves cleanly instead of hitting unreachable emulator IP 10.0.2.16.
"""
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
from typing import Optional, Tuple

LOCAL_FORWARD_PORT = 18080
EMULATOR_WS_PORT = 8080
DISCOVERY_UDP_PORT = 8081
CANDIDATE_BRIDGE_PORTS = (8080, 8082, 8083, 8084, 8085)

ADB_BIN = shutil.which("adb") or os.path.expanduser("~/Library/Android/sdk/platform-tools/adb")

_forward_lock = threading.Lock()
_state = {
    "emulator_serial": None,
    "forward_ok": False,
    "upstream_ok": False,
    "lan_ip": "127.0.0.1",
    "broadcast_ip": "255.255.255.255",
    "last_log": "",
}


def log(msg: str) -> None:
    ts = time.strftime("%H:%M:%S")
    print(f"[BRIDGE {ts}] {msg}", flush=True)


def get_lan_ip_and_broadcast() -> Tuple[str, str]:
    lan_ip = "127.0.0.1"
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            lan_ip = s.getsockname()[0]
    except Exception:
        pass
    parts = lan_ip.split(".")
    bcast = f"{parts[0]}.{parts[1]}.{parts[2]}.255" if len(parts) == 4 and lan_ip != "127.0.0.1" else "255.255.255.255"
    return lan_ip, bcast


def find_running_emulator() -> Optional[str]:
    if not os.path.exists(ADB_BIN):
        return None
    try:
        out = subprocess.check_output([ADB_BIN, "devices"], text=True, timeout=4.0)
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device" and parts[0].startswith("emulator-"):
                return parts[0]
    except Exception:
        pass
    return None


def probe_upstream_discover(timeout_s: float = 1.0) -> bool:
    try:
        with socket.create_connection(("127.0.0.1", LOCAL_FORWARD_PORT), timeout=timeout_s) as sock:
            sock.settimeout(timeout_s)
            sock.sendall(b"GET /discover HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
            resp = sock.recv(2048).decode("utf-8", errors="ignore")
            return "200" in resp and "imno-glasses-receiver" in resp
    except Exception:
        return False


def ensure_adb_forward(force: bool = False) -> bool:
    with _forward_lock:
        serial = find_running_emulator()
        _state["emulator_serial"] = serial
        if not serial:
            _state["forward_ok"] = False
            _state["upstream_ok"] = False
            return False

        needs_setup = force
        if not needs_setup:
            try:
                forwards = subprocess.check_output(
                    [ADB_BIN, "-s", serial, "forward", "--list"], text=True, timeout=4.0
                )
                expected = f"tcp:{LOCAL_FORWARD_PORT} tcp:{EMULATOR_WS_PORT}"
                if expected not in forwards:
                    needs_setup = True
            except Exception:
                needs_setup = True

        if needs_setup:
            try:
                subprocess.run(
                    [ADB_BIN, "-s", serial, "forward", f"tcp:{LOCAL_FORWARD_PORT}", f"tcp:{EMULATOR_WS_PORT}"],
                    check=True,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    timeout=5.0,
                )
                log(f"Re-established adb forward ({serial}): 127.0.0.1:{LOCAL_FORWARD_PORT} -> emulator:{EMULATOR_WS_PORT}")
                _state["forward_ok"] = True
            except Exception as exc:
                _state["forward_ok"] = False
                _state["upstream_ok"] = False
                log(f"adb forward failed for {serial}: {exc}")
                return False
        else:
            _state["forward_ok"] = True

        upstream_ok = probe_upstream_discover(timeout_s=0.8)
        _state["upstream_ok"] = upstream_ok
        return upstream_ok


def rewrite_discover_response(data: bytes, bind_port: int) -> bytes:
    if bind_port == EMULATOR_WS_PORT:
        return data
    old_frag = f'"wsPort":{EMULATOR_WS_PORT}'.encode("ascii")
    if old_frag not in data:
        return data
    new_frag = f'"wsPort":{bind_port}'.encode("ascii")
    rewritten = data.replace(old_frag, new_frag)
    if len(new_frag) != len(old_frag) and b"\r\n\r\n" in rewritten:
        header_bytes, body_bytes = rewritten.split(b"\r\n\r\n", 1)
        header_text = header_bytes.decode("ascii", errors="ignore")
        header_text = re.sub(
            r"Content-Length:\s*\d+",
            f"Content-Length: {len(body_bytes)}",
            header_text,
            flags=re.IGNORECASE,
        )
        rewritten = header_text.encode("ascii") + b"\r\n\r\n" + body_bytes
    return rewritten


def pipe(src: socket.socket, dst: socket.socket, bind_port: int = EMULATOR_WS_PORT, rewrite: bool = False) -> None:
    try:
        first = True
        while True:
            data = src.recv(65536)
            if not data:
                break
            if first and rewrite:
                data = rewrite_discover_response(data, bind_port)
                first = False
            dst.sendall(data)
    except Exception:
        pass
    finally:
        for sock in (src, dst):
            try:
                sock.close()
            except Exception:
                pass


def handle_tcp(client: socket.socket, bind_port: int) -> None:
    target = None
    try:
        try:
            target = socket.create_connection(("127.0.0.1", LOCAL_FORWARD_PORT), timeout=2.0)
        except OSError:
            # Self-heal adb forward immediately on first connection refusal
            if ensure_adb_forward(force=True):
                target = socket.create_connection(("127.0.0.1", LOCAL_FORWARD_PORT), timeout=2.0)
            else:
                raise
        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        target.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        threading.Thread(target=pipe, args=(client, target), daemon=True).start()
        threading.Thread(target=pipe, args=(target, client, bind_port, True), daemon=True).start()
    except Exception:
        try:
            client.close()
        except Exception:
            pass
        if target is not None:
            try:
                target.close()
            except Exception:
                pass


def build_discovery_payload(bind_port: int) -> bytes:
    lan_ip = _state["lan_ip"]
    return json.dumps({
        "service": "imno-glasses-receiver",
        "protocol": "ws-ingest-v1",
        "wsPort": bind_port,
        "wsPath": "/ingest",
        "wsUrl": f"ws://{lan_ip}:{bind_port}/ingest",
    }).encode("utf-8")


def health_and_beacon_loop(bind_port: int) -> None:
    beacon_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    beacon_sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    prev_status = None
    while True:
        lan_ip, bcast_ip = get_lan_ip_and_broadcast()
        _state["lan_ip"] = lan_ip
        _state["broadcast_ip"] = bcast_ip
        healthy = ensure_adb_forward(force=False)
        status_sig = (_state["emulator_serial"], _state["forward_ok"], healthy, lan_ip)
        if status_sig != prev_status:
            prev_status = status_sig
            if healthy:
                log(f"READY: ws://{lan_ip}:{bind_port}/ingest -> {_state['emulator_serial']}:{EMULATOR_WS_PORT}")
            elif _state["emulator_serial"]:
                log(f"WAITING: adb forward active on {_state['emulator_serial']} but IMNO_Phone_Receiver is not responding on :{EMULATOR_WS_PORT}")
            else:
                log("WAITING: no running Android emulator found via adb")

        if healthy and lan_ip != "127.0.0.1":
            payload = build_discovery_payload(bind_port)
            for target in {bcast_ip, "255.255.255.255"}:
                try:
                    beacon_sock.sendto(payload, (target, DISCOVERY_UDP_PORT))
                except Exception:
                    pass
        time.sleep(2.0)


def udp_responder(bind_port: int) -> None:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    sock.bind(("0.0.0.0", DISCOVERY_UDP_PORT))
    while True:
        try:
            data, addr = sock.recvfrom(1024)
            msg = data.decode("utf-8", errors="ignore").strip()
            if "IMNO_DISCOVER" in msg or "SG_DISCOVER" in msg or '"discover"' in msg:
                # Re-verify forward if it wasn't healthy yet
                if not _state["upstream_ok"]:
                    ensure_adb_forward(force=True)
                if _state["upstream_ok"] and _state["lan_ip"] != "127.0.0.1":
                    sock.sendto(build_discovery_payload(bind_port), addr)
        except Exception:
            pass


def start_mdns_advertiser(bind_port: int) -> Optional[subprocess.Popen]:
    dns_sd = shutil.which("dns-sd")
    if not dns_sd:
        return None
    try:
        proc = subprocess.Popen(
            [
                dns_sd,
                "-R",
                "IMNO-Phone-Receiver-MacBridge",
                "_imno-glasses._tcp",
                "local",
                str(bind_port),
                "wsPath=/ingest",
                f"wsPort={bind_port}",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        log(f"Registered macOS Bonjour service _imno-glasses._tcp. on port {bind_port}")
        return proc
    except Exception:
        return None


def main() -> None:
    srv = None
    bind_port = EMULATOR_WS_PORT
    for candidate in CANDIDATE_BRIDGE_PORTS:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            s.bind(("0.0.0.0", candidate))
            s.listen(64)
            srv = s
            bind_port = candidate
            break
        except OSError:
            s.close()
    if srv is None:
        raise RuntimeError(f"No free TCP port among {CANDIDATE_BRIDGE_PORTS}")

    lan_ip, bcast_ip = get_lan_ip_and_broadcast()
    _state["lan_ip"] = lan_ip
    _state["broadcast_ip"] = bcast_ip
    ensure_adb_forward(force=True)

    mdns_proc = start_mdns_advertiser(bind_port)

    def cleanup(_sig=None, _frame=None):
        if mdns_proc is not None:
            try:
                mdns_proc.terminate()
            except Exception:
                pass
        sys.exit(0)

    signal.signal(signal.SIGTERM, cleanup)
    signal.signal(signal.SIGINT, cleanup)

    log(f"Listening on 0.0.0.0:{bind_port} (LAN ws://{lan_ip}:{bind_port}/ingest -> 127.0.0.1:{LOCAL_FORWARD_PORT})")
    threading.Thread(target=health_and_beacon_loop, args=(bind_port,), daemon=True).start()
    threading.Thread(target=udp_responder, args=(bind_port,), daemon=True).start()

    while True:
        client, _ = srv.accept()
        threading.Thread(target=handle_tcp, args=(client, bind_port), daemon=True).start()


if __name__ == "__main__":
    main()
