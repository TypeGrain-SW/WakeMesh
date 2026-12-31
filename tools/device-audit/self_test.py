"""Self-test of device_audit on synthetic samples. All serials below are invented."""
from __future__ import annotations

import contextlib
import io
import json
import re
import unittest
from unittest import mock

import device_audit as da

USB_A, USB_B = "FAKESERIAL0A", "FAKESERIAL0B"
MDNS = "adb-FAKESERIAL0C-AbCdEf._adb-tls-connect._tcp"
TCP = "192.0.2.10:5555"

DEVICES = f"""List of devices attached
{USB_B}     device product:x model:SM_X130 device:x transport_id:2
{USB_A}     device product:x model:SM_X130 device:x transport_id:1
{MDNS}  device product:x model:SM_S948B device:x transport_id:3
{TCP}  unauthorized transport_id:4
"""

SAMPLE = {
    "props": "model=SM-X130\nandroid_release=17\nsdk=37\none_ui=80500\nsecurity_patch=2026-01-01\nabi=arm64-v8a\n"
             "soc=\nlow_ram=\ncrypto_state=encrypted\ncrypto_type=file\n",
    "features": "feature:android.hardware.bluetooth_le\nfeature:android.hardware.wifi.direct\n"
                "feature:android.hardware.vulkan.level=1\n",
    "mem": "MemTotal:        4194304 kB\nMemAvailable:    1048576 kB\n",
    "size": "Physical size: 800x1340\n",
    "density": "Physical density: 213\nOverride density: 160\n",
    "display": "density 213, 180.0 x 180.0 dpi\n",
    "battery": "  AC powered: true\n  USB powered: false\n  Charge counter: 2000000\n  status: 2\n  level: 50\n"
               "  temperature: 294\n  technology: Li-ion\n mProtectBatteryMode: 1\n",
    "capacity": "    Capacity: 4900, Computed drain: 0\n",
    "biometric": " ID(4), oemStrength: 255, updatedStrength: 255, modality 8, state: 0, cookie: 0\n",
    "thermal": "Thermal Status: 0\nCached temperatures:\n Temperature{mValue=99.0, mType=2, mName=B, mStatus=0}\n"
               "Current temperatures from HAL:\n Temperature{mValue=29.6, mType=2, mName=B, mStatus=0}\n"
               " Temperature{mValue=-274.0, mType=3, mName=S, mStatus=0}\nCurrent cooling devices from HAL:\n",
    "sensors": "android.sensor.accelerometer\n",
    "settings": "protect_battery=1\nbattery_protection_threshold=80\n",
    "gms": "    versionName=26.1.2 (1-2)\n",
    "lock": "    CredentialType: PIN\n",
}


def facts_of(**override: da.Reply) -> dict[str, da.Fact]:
    replies = {key: da.Reply(text) for key, text in SAMPLE.items()} | override
    return {fact.name: fact for fact in da.build_facts(replies)}


def completed(stdout: str, code: int = 0):
    return da.subprocess.CompletedProcess([], code, stdout, "")


def call_main(*argv: str, **patch) -> tuple[int, str, str]:
    out, err = io.StringIO(), io.StringIO()
    with mock.patch.object(da, "run_adb", **patch), contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = da.main(list(argv))
    return code, out.getvalue(), err.getvalue()


def fake_adb(_adb: str, args: list[str], _timeout: float):
    if args[0] == "devices":
        return completed(DEVICES)
    key = next(k for k, command in da.COMMANDS.items() if command == args[-1])
    leak = f"leak {args[1]} {args[1].lower()} 02:00:5e:00:53:01\n" if key == "props" else ""
    text = SAMPLE[key].replace("model=SM-X130", f"model=SM-X130 {leak.strip()}")
    return completed(text)


class MaskingTest(unittest.TestCase):
    def assert_clean(self, text: str) -> None:
        for secret in (USB_A, USB_B, MDNS, "FAKESERIAL0C", "192.0.2.10", "02:00:5e"):
            self.assertNotIn(secret.lower(), text.lower())

    def test_aliases_do_not_depend_on_adb_order(self):
        lines = DEVICES.splitlines()
        reversed_output = "\n".join([lines[0], *reversed(lines[1:])])
        first = {d.serial: d.alias for d in da.parse_devices(DEVICES)}
        self.assertEqual(first, {d.serial: d.alias for d in da.parse_devices(reversed_output)})
        self.assertEqual(sorted(first.values()), ["DEV-1", "PHONE-1", "TAB-1", "TAB-2"])

    def test_list_and_audit_never_print_serials(self):
        for argv in (["--list"], ["--all-authorized"], ["--all-authorized", "--json"], ["--device", "TAB-2"]):
            code, out, err = call_main(*argv, side_effect=fake_adb)
            self.assertEqual(code, da.EXIT_OK, argv)
            self.assert_clean(out + err)
        self.assertIn("leak TAB-2", out)

    def test_json_is_valid(self):
        _, out, _ = call_main("--all-authorized", "--json", side_effect=fake_adb)
        self.assertEqual(set(json.loads(out)), {"PHONE-1", "TAB-1", "TAB-2"})

    def test_failing_device_reports_no_data(self):
        def broken(adb, args, timeout):
            return completed(DEVICES) if args[0] == "devices" else da.subprocess.CompletedProcess(
                [], 1, "", f"adb: device '{args[1]}' not found")
        code, out, err = call_main("--device", "TAB-1", side_effect=broken)
        self.assertEqual(code, da.EXIT_INCOMPLETE)
        self.assert_clean(out + err)


class ParsingTest(unittest.TestCase):
    def test_values(self):
        facts = facts_of()
        expected = {
            "one_ui": "8.5", "ram_total": "4.00 GiB", "screen_dp": "800x1340, sw800dp", "screen_diagonal": "8.7 in",
            "battery_temperature": "29.4 C", "battery_power": "charging, AC", "battery_capacity_estimate": "4000 mAh",
            "battery_capacity_profile": "4900 mAh", "thermal_battery": "29.6 C", "thermal_status": "none",
            "biometric_class.face": "Class 2 (WEAK)", "gms_version": "26.1.2", "secure_lock_configured": "yes",
            "direct_boot_storage": "file-based encryption", "setting.protect_battery": "1",
        }
        self.assertEqual(expected, {name: facts[name].value for name in expected})

    def test_status_is_not_confused(self):
        facts = facts_of()
        self.assertEqual(facts["feature.ble"].status, da.OK)
        self.assertEqual(facts["feature.fingerprint"].status, da.UNSUPPORTED)
        self.assertEqual(facts["biometric_class.fingerprint"].status, da.UNKNOWN)
        self.assertEqual(facts["sensor.light"].status, da.UNKNOWN)
        self.assertEqual(facts["thermal_skin"].status, da.UNKNOWN)
        self.assertEqual(facts["soc"].status, da.UNKNOWN)

    def test_missing_and_denied(self):
        missing = da.classify("", "Can't find service: fingerprint", 0)
        denied = da.classify("Permission Denial: can't dump", "", 0)
        self.assertEqual((missing.error, denied.error), (da.UNKNOWN, da.DENIED))
        self.assertEqual(facts_of(features=missing)["feature.ble"].status, da.UNKNOWN)
        self.assertEqual(facts_of(biometric=denied)["biometric_class.face"].status, da.DENIED)

    def test_broken_filter_is_not_a_denial(self):
        reply = da.classify("", "grep: bad regex 'x|Permission Denial|SecurityException'", 2)
        self.assertEqual(reply.error, da.UNKNOWN)

    def test_all_sources_missing(self):
        lost = {key: da.Reply("", da.UNKNOWN) for key in SAMPLE}
        self.assertEqual({f.status for f in facts_of(**lost).values()}, {da.UNKNOWN})

    def test_lock_type_is_hidden(self):
        self.assertNotIn("PIN", repr(facts_of()["secure_lock_configured"]))
        self.assertEqual(facts_of(lock=da.Reply("CredentialType: NONE"))["secure_lock_configured"].value, "no")


class SafetyTest(unittest.TestCase):
    def test_commands_only_read(self):
        allowed = re.compile(r"(echo \w+=\$\(getprop [\w.]+\)|pm list features|cat /proc/meminfo|wm (size|density)|"
                             r"dumpsys (display|battery|batterystats|biometric|thermalservice|sensorservice|"
                             r"lock_settings|package com\.google\.android\.gms)|settings list global)")
        for command in da.COMMANDS.values():
            for part in command.split("; "):
                self.assertRegex(part.split(" | ")[0], rf"^{allowed.pattern}$")
            self.assertNotIn(">", command)

    def test_error_exit_codes(self):
        cases = [
            (["--list"], {"side_effect": FileNotFoundError}, da.EXIT_NO_ADB),
            (["--list"], {"return_value": completed("List of devices attached\n\n")}, da.EXIT_NO_DEVICE),
            (["--all-authorized"], {"return_value": completed(f"{USB_A}\tunauthorized\n")}, da.EXIT_NO_DEVICE),
            (["--device", "TAB-9"], {"return_value": completed(DEVICES)}, da.EXIT_BAD_ALIAS),
            (["--device", "DEV-1"], {"return_value": completed(DEVICES)}, da.EXIT_NO_DEVICE),
        ]
        for argv, patch, expected in cases:
            code, _, err = call_main(*argv, **patch)
            self.assertEqual(code, expected, argv)
            self.assertTrue(err.startswith("error: "))

    def test_timeout_is_unknown(self):
        with mock.patch.object(da, "run_adb", side_effect=da.subprocess.TimeoutExpired("adb", 1)):
            reply = da.shell("adb", USB_A, "x", da.time.monotonic() + 5)
        self.assertEqual((reply.error, reply.reason), (da.UNKNOWN, "timeout"))


def run_self_test() -> bool:
    suite = unittest.defaultTestLoader.loadTestsFromName(__name__)
    return unittest.TextTestRunner(verbosity=1).run(suite).wasSuccessful()
