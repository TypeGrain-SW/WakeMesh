"""Brings adb over Wi-Fi back on port 5555 without a cable (Android 17+, "Wireless debugging" on).

A reboot closes port 5555, but wireless debugging comes back on a trusted network with a random port.
The script finds that port with an mDNS query, connects, and asks the device to open 5555 again.

    python -I wifi_adb.py ADDRESS [--wait 120]     repair one device
    python -I wifi_adb.py ADDRESS --enable         turn wireless debugging on first, over any working adb link
"""
import argparse
import os
import select
import shutil
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

SERVICE = "_adb-tls-connect._tcp.local"
MDNS = ("224.0.0.251", 5353)
TYPE_PTR, TYPE_SRV = 12, 33
UNICAST_REPLY = 0x8001
FIXED_PORT = 5555


def adb_path() -> str:
    home = os.environ.get("ANDROID_HOME") or Path.home() / "AppData/Local/Android/Sdk"
    found = shutil.which("adb", path=str(Path(home) / "platform-tools")) or shutil.which("adb")
    return found or sys.exit("adb is not found, set ANDROID_HOME")


def adb(*args: str, timeout: float = 15) -> str:
    try:
        done = subprocess.run([adb_path(), *args], capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return "timeout"
    return (done.stdout + done.stderr).decode("utf-8", "replace").strip()


def is_online(serial: str) -> bool:
    return adb("-s", serial, "shell", "echo ok", timeout=8) == "ok"


def skip_name(data: bytes, at: int) -> int:
    while data[at]:
        if data[at] >= 0xC0:
            return at + 2
        at += data[at] + 1
    return at + 1


def srv_ports(data: bytes) -> list[int]:
    """Ports of all SRV records in one DNS reply."""
    questions, *records = struct.unpack(">4H", data[4:12])
    at, ports = 12, []
    for _ in range(questions):
        at = skip_name(data, at) + 4
    for _ in range(sum(records)):
        at = skip_name(data, at)
        kind, _, _, size = struct.unpack(">HHIH", data[at : at + 10])
        at += 10
        if kind == TYPE_SRV:
            ports.append(struct.unpack(">H", data[at + 4 : at + 6])[0])
        at += size
    return ports


def discover(address: str, seconds: float = 3) -> int | None:
    """Port of wireless debugging of this device, or None. adb itself may look at the wrong network adapter."""
    name = b"".join(bytes([len(part)]) + part.encode() for part in SERVICE.split("."))
    query = struct.pack(">6H", 0, 0, 1, 0, 0, 0) + name + b"\0" + struct.pack(">2H", TYPE_PTR, UNICAST_REPLY)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as route:
        route.connect((address, 9))
        local = route.getsockname()[0]
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as mdns:
        mdns.bind((local, 0))
        mdns.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(local))
        mdns.sendto(query, MDNS)
        end = time.monotonic() + seconds
        while (left := end - time.monotonic()) > 0:
            if not select.select([mdns], [], [], left)[0]:
                break
            data, sender = mdns.recvfrom(9000)
            try:
                ports = srv_ports(data) if sender[0] == address and b"_adb-tls-connect" in data else []
            except (IndexError, struct.error):
                ports = []
            if ports:
                return ports[0]
    return None


def repair(address: str, wait: float) -> bool:
    fixed, started = f"{address}:{FIXED_PORT}", time.monotonic()
    while True:
        adb("connect", fixed, timeout=8)
        if is_online(fixed):
            print(f"OK: {fixed} works after {time.monotonic() - started:.0f} s")
            return True
        adb("disconnect", fixed)
        port = discover(address)
        if port:
            secure = f"{address}:{port}"
            print(f"{time.monotonic() - started:5.0f} s  wireless debugging on {secure}: {adb('connect', secure)}")
            if is_online(secure):
                print(f"{time.monotonic() - started:5.0f} s  {adb('-s', secure, 'tcpip', str(FIXED_PORT))}")
                time.sleep(2)
            # The port has changed or the daemon restarts: the old entry would stay in the list as offline.
            adb("disconnect", secure)
        if time.monotonic() - started > wait:
            print(f"FAIL: {address} does not answer; is Wi-Fi on, and the tablet unlocked once after its reboot?")
            return False
        time.sleep(1)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("address", help="IPv4 address of the device")
    parser.add_argument("--wait", type=float, default=120, help="seconds to keep trying")
    parser.add_argument("--enable", metavar="SERIAL", nargs="?", const="", help="turn wireless debugging on first")
    options = parser.parse_args()
    if options.enable is not None:
        serial = options.enable or f"{options.address}:{FIXED_PORT}"
        print(adb("-s", serial, "shell", "settings put global adb_wifi_enabled 1; sleep 2; settings get global adb_wifi_enabled"))
    return 0 if repair(options.address, options.wait) else 1


if __name__ == "__main__":
    sys.exit(main())
