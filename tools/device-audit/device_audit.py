#!/usr/bin/env python3
"""Read-only capability audit of Android test devices over adb.

Serial numbers are kept in memory only: every line printed goes through Redactor.
Device output is filtered on the device or in memory; raw output is never stored.
"""
from __future__ import annotations

import argparse
import json
import math
import re
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from typing import Callable

OK, UNKNOWN, UNSUPPORTED, DENIED = "OK", "UNKNOWN", "UNSUPPORTED", "PERMISSION_DENIED"

EXIT_OK, EXIT_SELF_TEST, EXIT_USAGE, EXIT_NO_ADB, EXIT_NO_DEVICE, EXIT_BAD_ALIAS, EXIT_INCOMPLETE = range(7)

COMMAND_TIMEOUT_S = 10.0
TOTAL_BUDGET_S = 50.0
WORKERS_PER_DEVICE = 4
MIN_SERIAL_PART = 6

DENIED_PATTERN = "Permission Denial|SecurityException|not allowed"
MISSING_PATTERN = "Can't find service|No shell command implementation|not found|inaccessible"

FEATURES = {
    "ble": "android.hardware.bluetooth_le",
    "wifi_direct": "android.hardware.wifi.direct",
    "wifi_aware": "android.hardware.wifi.aware",
    "fingerprint": "android.hardware.fingerprint",
    "face": "android.hardware.biometrics.face",
    "camera_any": "android.hardware.camera.any",
    "camera_front": "android.hardware.camera.front",
    "microphone": "android.hardware.microphone",
    "light": "android.hardware.sensor.light",
    "proximity": "android.hardware.sensor.proximity",
    "accelerometer": "android.hardware.sensor.accelerometer",
    "telephony": "android.hardware.telephony",
    "secure_lock_screen": "android.software.secure_lock_screen",
    "device_admin": "android.software.device_admin",
}

BATTERY_SETTINGS = (
    "protect_battery", "battery_protection_threshold", "battery_protection_recharge_level",
    "battery_protection_default_value", "adaptive_protection_current_switch_value",
)

PROPS = {
    "model": "ro.product.model",
    "android_release": "ro.build.version.release",
    "sdk": "ro.build.version.sdk",
    "one_ui": "ro.build.version.oneui",
    "security_patch": "ro.build.version.security_patch",
    "abi": "ro.product.cpu.abilist",
    "soc": "ro.soc.model",
    "low_ram": "ro.config.low_ram",
    "crypto_state": "ro.crypto.state",
    "crypto_type": "ro.crypto.type",
}

# Each device command is fixed here. Nothing from the command line reaches the device shell.
_GREP = "grep -E '{0}|" + DENIED_PATTERN + "'"
COMMANDS = {
    "props": "; ".join(f"echo {k}=$(getprop {p})" for k, p in PROPS.items()),
    "features": "pm list features",
    "mem": "cat /proc/meminfo | " + _GREP.format("^MemTotal|^MemAvailable"),
    "size": "wm size",
    "density": "wm density",
    "display": "dumpsys display | " + _GREP.format("density [0-9]+, [0-9.]+ x [0-9.]+ dpi") + " | head -1",
    "battery": "dumpsys battery | " + _GREP.format(
        "^ *(level|status|temperature|technology|voltage|Charge counter|(AC|USB|Wireless|Dock) powered"
        "|mProtectBatteryMode|mProtectionThreshold|mMaximumProtectionThreshold|mSavedBatteryAsoc):"),
    "capacity": "dumpsys batterystats | " + _GREP.format("^ *(Estimated battery c|C)apacity:") + " | head -1",
    "biometric": "dumpsys biometric | " + _GREP.format("^ *ID\\([0-9]+\\), oemStrength"),
    "thermal": "dumpsys thermalservice",
    "sensors": "dumpsys sensorservice | grep -oE 'android\\.sensor\\.(light|proximity|accelerometer)|"
               + DENIED_PATTERN + "' | sort -u",
    "settings": "settings list global | " + _GREP.format("^(" + "|".join(BATTERY_SETTINGS) + ")="),
    "gms": "dumpsys package com.google.android.gms | " + _GREP.format("^ +versionName=") + " | head -1",
    "lock": "dumpsys lock_settings | " + _GREP.format("^ *CredentialType:") + " | head -1",
}


@dataclass(frozen=True)
class Reply:
    """Result of one command. error is None, UNKNOWN or PERMISSION_DENIED."""
    text: str
    error: str | None = None
    reason: str = ""


@dataclass(frozen=True)
class Fact:
    name: str
    value: str
    status: str
    source: str


@dataclass(frozen=True)
class Device:
    serial: str
    state: str
    model: str
    alias: str


class AuditError(Exception):
    def __init__(self, message: str, code: int):
        super().__init__(message)
        self.code = code


class Redactor:
    """Removes serials (also those embedded in mDNS names), MAC and IPv4 addresses."""

    MAC = re.compile(r"(?i)\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\b")
    IPV4 = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}(?::\d+)?\b")

    def __init__(self, devices: list[Device]):
        pairs: dict[str, str] = {}
        for device in devices:
            parts = [device.serial]
            mdns = re.match(r"adb-(.+)-[^-]+\._adb", device.serial)
            if mdns and len(mdns.group(1)) >= MIN_SERIAL_PART:
                parts.append(mdns.group(1))
            for part in parts:
                pairs[part] = device.alias
        self._pairs = sorted(pairs.items(), key=lambda item: -len(item[0]))

    def __call__(self, text: str) -> str:
        for serial, alias in self._pairs:
            text = re.sub(re.escape(serial), alias, text, flags=re.IGNORECASE)
        return self.IPV4.sub("<ip>", self.MAC.sub("<mac>", text))


# ---------- adb ----------

def classify(stdout: str, stderr: str, returncode: int) -> Reply:
    # A failed device-side grep echoes its own pattern, which contains the denial markers.
    if any(line.startswith("grep: ") for line in stderr.splitlines()):
        return Reply("", UNKNOWN, "device-side filter failed")
    both = stdout + "\n" + stderr
    if re.search(DENIED_PATTERN, both, re.IGNORECASE):
        return Reply("", DENIED, "permission denied")
    if re.search(MISSING_PATTERN, stderr) or re.match(r"\s*Can't find service", stdout):
        return Reply("", UNKNOWN, "service or command is missing")
    if not stdout.strip():
        return Reply("", UNKNOWN, f"empty output, exit code {returncode}")
    return Reply(stdout.replace("\r", ""))


def run_adb(adb: str, args: list[str], timeout: float) -> subprocess.CompletedProcess:
    return subprocess.run([adb, *args], capture_output=True, stdin=subprocess.DEVNULL, text=True,
                          encoding="utf-8", errors="replace", timeout=timeout)


def shell(adb: str, serial: str, command: str, deadline: float) -> Reply:
    remaining = min(COMMAND_TIMEOUT_S, deadline - time.monotonic())
    if remaining <= 0:
        return Reply("", UNKNOWN, "run time budget is spent")
    try:
        done = run_adb(adb, ["-s", serial, "shell", command], remaining)
    except subprocess.TimeoutExpired:
        return Reply("", UNKNOWN, "timeout")
    except OSError:
        return Reply("", UNKNOWN, "adb failed to start")
    return classify(done.stdout, done.stderr, done.returncode)


def alias_prefix(model: str) -> str:
    if re.match(r"SM[-_][XT]\d", model):
        return "TAB"
    if re.match(r"SM[-_][SAFGMN]\d", model):
        return "PHONE"
    return "DEV"


def parse_devices(output: str) -> list[Device]:
    rows = []
    for line in output.splitlines():
        match = re.match(r"(\S+)\s+(device|unauthorized|offline|authorizing|connecting|recovery|sideload|"
                         r"bootloader|no permissions)\b(.*)", line)
        if match:
            model = re.search(r"\bmodel:(\S+)", match.group(3))
            rows.append((match.group(1), match.group(2), model.group(1) if model else UNKNOWN))
    counters: dict[str, int] = {}
    devices = []
    for serial, state, model in sorted(rows):
        prefix = alias_prefix(model)
        counters[prefix] = counters.get(prefix, 0) + 1
        devices.append(Device(serial, state, model, f"{prefix}-{counters[prefix]}"))
    return devices


def list_devices(adb: str) -> list[Device]:
    try:
        done = run_adb(adb, ["devices", "-l"], COMMAND_TIMEOUT_S)
    except FileNotFoundError:
        raise AuditError("adb not found. Install Android Platform Tools, add adb to PATH or pass --adb.",
                         EXIT_NO_ADB) from None
    except (OSError, subprocess.TimeoutExpired) as error:
        raise AuditError(f"adb does not respond ({type(error).__name__}).", EXIT_NO_ADB) from None
    if done.returncode != 0:
        raise AuditError(f"'adb devices' failed, exit code {done.returncode}.", EXIT_NO_ADB)
    devices = parse_devices(done.stdout)
    if not devices:
        raise AuditError("No devices. Connect a device, enable USB debugging, check the cable.", EXIT_NO_DEVICE)
    return devices


# ---------- parsing ----------

def parse_props(reply: Reply) -> list[Fact]:
    values = dict(line.split("=", 1) for line in reply.text.splitlines() if "=" in line)
    facts = []
    for key, prop in PROPS.items():
        value = values.get(key, "").strip()
        if key == "one_ui" and re.fullmatch(r"\d{5,6}", value):
            value = f"{int(value) // 10000}.{int(value) // 100 % 100}"
        status = OK if value else (reply.error or UNKNOWN)
        facts.append(Fact(key, value, status, f"getprop {prop}"))
    crypto = values.get("crypto_type", "").strip()
    direct_boot = {"file": ("file-based encryption", OK), "block": ("full-disk encryption", UNSUPPORTED)}
    value, status = direct_boot.get(crypto, ("", reply.error or UNKNOWN))
    facts.append(Fact("direct_boot_storage", value, status, "getprop ro.crypto.type"))
    return facts


def parse_features(reply: Reply) -> list[Fact]:
    declared = {line[8:].split("=")[0].strip() for line in reply.text.splitlines() if line.startswith("feature:")}
    facts = []
    for name, feature in FEATURES.items():
        if not declared:
            value, status = "", reply.error or UNKNOWN
        elif feature in declared:
            value, status = "declared", OK
        else:
            value, status = "not declared", UNSUPPORTED
        facts.append(Fact(f"feature.{name}", value, status, f"pm list features: {feature}"))
    return facts


def parse_memory(reply: Reply) -> list[Fact]:
    facts = []
    for name, key in (("ram_total", "MemTotal"), ("ram_available", "MemAvailable")):
        match = re.search(rf"{key}:\s+(\d+) kB", reply.text)
        value = f"{int(match.group(1)) / 1024 / 1024:.2f} GiB" if match else ""
        facts.append(Fact(name, value, OK if match else reply.error or UNKNOWN, f"/proc/meminfo {key}"))
    return facts


def parse_screen(size: Reply, density: Reply, display: Reply) -> list[Fact]:
    def last(pattern: str, text: str) -> re.Match | None:
        found = list(re.finditer(pattern, text))  # an override, if any, follows the physical value
        return found[-1] if found else None

    pixels = last(r"size: (\d+)x(\d+)", size.text)
    dpi = last(r"density: (\d+)", density.text)
    physical = re.search(r"density \d+, ([\d.]+) x ([\d.]+) dpi", display.text)
    facts = [
        Fact("screen_px", f"{pixels[1]}x{pixels[2]}" if pixels else "", OK if pixels else size.error or UNKNOWN,
             "wm size"),
        Fact("screen_density", dpi[1] if dpi else "", OK if dpi else density.error or UNKNOWN, "wm density"),
    ]
    if pixels and dpi:
        width, height = (round(int(p) * 160 / int(dpi[1])) for p in pixels.groups())
        facts.append(Fact("screen_dp", f"{width}x{height}, sw{min(width, height)}dp", OK, "computed: px*160/density"))
    else:
        facts.append(Fact("screen_dp", "", UNKNOWN, "computed: px*160/density"))
    native = re.search(r"Physical size: (\d+)x(\d+)", size.text)
    if native and physical and float(physical[1]) > 0 and float(physical[2]) > 0:
        inches = math.hypot(int(native[1]) / float(physical[1]), int(native[2]) / float(physical[2]))
        facts.append(Fact("screen_diagonal", f"{inches:.1f} in", OK, "computed: px / xDpi,yDpi (dumpsys display)"))
    else:
        facts.append(Fact("screen_diagonal", "", display.error or UNKNOWN, "dumpsys display"))
    return facts


def parse_battery(reply: Reply, capacity: Reply) -> list[Fact]:
    def field(key: str) -> str:
        match = re.search(rf"^ *{key}: *(.+?) *$", reply.text, re.MULTILINE)
        return match.group(1) if match else ""

    def fact(name: str, value: str, key: str) -> Fact:
        return Fact(name, value, OK if value else reply.error or UNKNOWN, f"dumpsys battery: {key}")

    def integer(key: str) -> int | None:
        value = field(key)
        return int(value) if re.fullmatch(r"-?\d+", value) else None

    level, temperature, counter = integer("level"), integer("temperature"), integer("Charge counter")
    states = {"1": "unknown", "2": "charging", "3": "discharging", "4": "not charging", "5": "full"}
    status = states.get(field("status"), "")
    plugged = [kind for kind in ("AC", "USB", "Wireless", "Dock") if field(f"{kind} powered") == "true"]
    power = f"{status}, {'+'.join(plugged) or 'unplugged'}" if status else ""
    counter_ok = counter is not None and counter > 0
    facts = [
        fact("battery_level", f"{level}%" if level is not None else "", "level"),
        fact("battery_power", power, "status, powered"),
        fact("battery_temperature", f"{temperature / 10:.1f} C" if temperature is not None else "", "temperature"),
        fact("battery_technology", field("technology"), "technology"),
        fact("battery_charge_counter", f"{counter / 1000:.0f} mAh" if counter_ok else "", "Charge counter"),
    ]
    estimate = f"{counter / 10 / level:.0f} mAh" if counter_ok and level else ""
    facts.append(Fact("battery_capacity_estimate", estimate, OK if estimate else UNKNOWN,
                      "computed: charge counter / level"))
    match = re.search(r"apacity: *(\d+)", capacity.text)
    facts.append(Fact("battery_capacity_profile", f"{match.group(1)} mAh" if match else "",
                      OK if match else capacity.error or UNKNOWN, "dumpsys batterystats: Capacity"))
    for name, key in (("protect_mode", "mProtectBatteryMode"), ("protect_threshold", "mProtectionThreshold"),
                      ("protect_threshold_max", "mMaximumProtectionThreshold")):
        facts.append(fact(name, field(key), key))
    return facts


def parse_settings(reply: Reply) -> list[Fact]:
    values = dict(line.strip().split("=", 1) for line in reply.text.splitlines() if "=" in line)
    return [Fact(f"setting.{key}", values.get(key, ""), OK if values.get(key) else reply.error or UNKNOWN,
                 f"settings list global: {key}") for key in BATTERY_SETTINGS]


def parse_biometric(reply: Reply) -> list[Fact]:
    # Values of BiometricManager.Authenticators; modality bits: 2 fingerprint, 4 iris, 8 face.
    classes = {15: "Class 3 (STRONG)", 255: "Class 2 (WEAK)", 4095: "Class 1 (CONVENIENCE)"}
    modalities = {"2": "fingerprint", "4": "iris", "8": "face"}
    found = {modalities.get(m[2], f"modality {m[2]}"): classes.get(int(m[1]), f"strength {m[1]}")
             for m in re.finditer(r"updatedStrength: (\d+), modality (\d+)", reply.text)}
    names = ["fingerprint", "face", *sorted(set(found) - {"fingerprint", "face"})]
    return [Fact(f"biometric_class.{name}", found.get(name, ""), OK if name in found else reply.error or UNKNOWN,
                 "dumpsys biometric: updatedStrength") for name in names]


def parse_thermal(reply: Reply) -> list[Fact]:
    status = re.search(r"Thermal Status: (\d+)", reply.text)
    names = ("none", "light", "moderate", "severe", "critical", "emergency", "shutdown")
    value = names[int(status[1])] if status and int(status[1]) < len(names) else ""
    facts = [Fact("thermal_status", value, OK if value else reply.error or UNKNOWN, "dumpsys thermalservice")]
    current = reply.text.partition("Current temperatures from HAL:")[2].partition("Current cooling")[0]
    for name, kind in (("thermal_battery", 2), ("thermal_skin", 3)):
        # 0.0 and values below -50 are placeholders of absent sensors.
        temps = [float(t) for t in re.findall(rf"mValue=(-?[\d.]+), mType={kind},", current)]
        temps = [t for t in temps if t > -50 and t != 0.0]
        facts.append(Fact(name, f"{max(temps):.1f} C" if temps else "", OK if temps else reply.error or UNKNOWN,
                          f"dumpsys thermalservice: HAL type {kind}"))
    return facts


def parse_sensors(reply: Reply) -> list[Fact]:
    seen = set(re.findall(r"android\.sensor\.(\w+)", reply.text))
    # An absent line is not proof of absence here: the dump format depends on the firmware.
    return [Fact(f"sensor.{name}", "listed" if name in seen else "", OK if name in seen else reply.error or UNKNOWN,
                 "dumpsys sensorservice") for name in ("light", "proximity", "accelerometer")]


def parse_gms(reply: Reply) -> list[Fact]:
    match = re.search(r"versionName=(\S+)", reply.text)
    return [Fact("gms_version", match[1] if match else "", OK if match else reply.error or UNKNOWN,
                 "dumpsys package com.google.android.gms")]


def parse_lock(reply: Reply) -> list[Fact]:
    # Only yes/no leaves this function: the credential type is private.
    match = re.search(r"CredentialType: *(\w+)", reply.text)
    value = "" if not match else "no" if match[1].upper() == "NONE" else "yes"
    return [Fact("secure_lock_configured", value, OK if match else reply.error or UNKNOWN,
                 "dumpsys lock_settings (yes/no only)")]


def build_facts(replies: dict[str, Reply]) -> list[Fact]:
    r = replies
    return [
        *parse_props(r["props"]), *parse_memory(r["mem"]), *parse_screen(r["size"], r["density"], r["display"]),
        *parse_battery(r["battery"], r["capacity"]), *parse_settings(r["settings"]), *parse_thermal(r["thermal"]),
        *parse_features(r["features"]), *parse_sensors(r["sensors"]), *parse_biometric(r["biometric"]),
        *parse_gms(r["gms"]), *parse_lock(r["lock"]),
    ]


# ---------- run and output ----------

def audit(devices: list[Device], ask: Callable[[Device, str], Reply]) -> dict[str, list[Fact]]:
    with ThreadPoolExecutor(max_workers=WORKERS_PER_DEVICE * len(devices)) as pool:
        jobs = {(d.alias, key): pool.submit(ask, d, command)
                for key, command in COMMANDS.items() for d in devices}
        replies = {job: future.result() for job, future in jobs.items()}
    return {d.alias: build_facts({key: replies[d.alias, key] for key in COMMANDS}) for d in devices}


def render_markdown(report: dict[str, list[Fact]]) -> str:
    aliases = list(report)
    lines = ["| Fact | " + " | ".join(aliases) + " | Source |", "|---" * (len(aliases) + 2) + "|"]
    by_alias = {alias: {fact.name: fact for fact in facts} for alias, facts in report.items()}
    rows = {fact.name: fact.source for facts in report.values() for fact in facts}
    for name, source in rows.items():
        cells = []
        for alias in aliases:
            fact = by_alias[alias].get(name)
            cells.append(UNKNOWN if fact is None else fact.value if fact.status == OK else fact.status)
        lines.append(f"| {name} | " + " | ".join(cells) + f" | {source} |")
    return "\n".join(lines)


def render_json(report: dict[str, list[Fact]]) -> str:
    return json.dumps({alias: {f.name: {"value": f.value or None, "status": f.status, "source": f.source}
                               for f in facts} for alias, facts in report.items()}, indent=2, ensure_ascii=False)


def select(devices: list[Device], aliases: list[str] | None) -> list[Device]:
    if aliases:
        known = {d.alias: d for d in devices}
        missing = [a for a in aliases if a not in known]
        if missing:
            raise AuditError(f"Unknown alias. Available: {', '.join(known)}.", EXIT_BAD_ALIAS)
        chosen = [known[a] for a in dict.fromkeys(aliases)]
        blocked = [d for d in chosen if d.state != "device"]
        if blocked:
            raise AuditError("Not ready: " + ", ".join(f"{d.alias} ({d.state})" for d in blocked)
                             + ". Confirm USB debugging on the device.", EXIT_NO_DEVICE)
        return chosen
    ready = [d for d in devices if d.state == "device"]
    if not ready:
        raise AuditError("No authorized devices. Confirm USB debugging on the device.", EXIT_NO_DEVICE)
    return ready


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Read-only Android device audit. Serials are never printed.")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--list", action="store_true", help="show aliases, models and adb state only")
    mode.add_argument("--device", action="append", metavar="ALIAS", help="audit this device (repeatable)")
    mode.add_argument("--all-authorized", action="store_true", help="audit every authorized device")
    mode.add_argument("--self-test", action="store_true", help="check masking and parsing without devices")
    parser.add_argument("--json", action="store_true", help="JSON instead of a Markdown table")
    parser.add_argument("--adb", default="adb", help="path to adb (default: from PATH)")
    options = parser.parse_args(argv)
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")

    if options.self_test:
        sys.dont_write_bytecode = True
        from self_test import run_self_test
        return EXIT_OK if run_self_test() else EXIT_SELF_TEST
    try:
        devices = list_devices(options.adb)
        redact = Redactor(devices)
        if options.list:
            for d in devices:
                print(redact(f"{d.alias}\t{d.model}\t{d.state}"))
            return EXIT_OK
        chosen = select(devices, options.device)
        deadline = time.monotonic() + TOTAL_BUDGET_S
        report = audit(chosen, lambda d, command: shell(options.adb, d.serial, command, deadline))
        print(redact(render_json(report) if options.json else render_markdown(report)))
        dead = [alias for alias, facts in report.items() if all(f.status != OK for f in facts)]
        if dead:
            raise AuditError(f"No data from: {', '.join(dead)}.", EXIT_INCOMPLETE)
        return EXIT_OK
    except AuditError as error:
        print(f"error: {error}", file=sys.stderr)
        return error.code


if __name__ == "__main__":
    sys.exit(main())
