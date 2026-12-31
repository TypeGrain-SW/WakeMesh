#!/usr/bin/env python3
"""Silent acceptance checks of the debug build on one chosen test device. See README.md."""
from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import time
from contextlib import contextmanager
from collections.abc import Iterator
from pathlib import Path

PACKAGE = "dev.wakemesh.app.debug"
CORE = PACKAGE + ":core"
RECEIVER = f"{PACKAGE}/dev.wakemesh.app.debug.DebugCommandReceiver"
MAIN = f"{PACKAGE}/dev.wakemesh.app.MainActivity"
PRIVATE = f"{PACKAGE}/dev.wakemesh.app.PrivateActivity"
KEY_HOME, KEY_BACK, KEY_SHIFT, KEY_ENTER, KEY_RECENTS, KEY_SLEEP, KEY_WAKE = 3, 4, 59, 66, 187, 223, 224
PRIVATE_TEXTS = {"Alarms", "No alarms yet", "Add alarm"}
# The debug command rounds the time up to a whole minute.
ROUNDING_SEC = 60
REBOOT_LEAD_SEC = 130
RING_LIMIT_SEC = REBOOT_LEAD_SEC + ROUNDING_SEC + 10
FLAG_SECURE = 0x2000
# Without the watchdog the system waits about four times longer after every death.
CORE_DEATHS = 5
# SessionManager.IDLE_TIMEOUT_MS, and a turn late enough to tell a prolonged session from an ordinary one.
IDLE_SEC = 30
LATE_TURN_SEC = 20
# The watchdog period is 15 s, the rest is the start of the process and the polling.
RETURN_LIMIT_SEC = 20
# The app shows the notification again every 8 s.
SHOWN_AGAIN_SEC = 12
# The next time the ring screen leaves the user a pause for the PIN or an emergency number.
REOPENED_AGAIN_SEC = 40
PLAYING = "playing=1 other=0"
IDLE = "playing=0 other=0"
# The ring reaches the full volume in 40 s.
RAMP_LIMIT_SEC = 55


def find_adb() -> str:
    home = os.environ.get("ANDROID_HOME")
    local = shutil.which("adb", path=str(Path(home, "platform-tools"))) if home else None
    found = local or shutil.which("adb")
    if not found:
        sys.exit("adb is not found: set ANDROID_HOME or PATH")
    return found


def reached(state: str, expected: str) -> bool:
    """A snoozed alarm is silent too, so silence alone does not prove a Stop."""
    return expected in state and (expected != IDLE or "mode=AMBIENT" in state)


def is_secure(window: str) -> bool:
    flags = re.search(r"\bfl=([0-9a-f]+)", window)
    return bool(flags) and int(flags[1], 16) & FLAG_SECURE != 0


class Device:
    def __init__(self, serial: str) -> None:
        self.adb = find_adb()
        self.serial = serial
        self.started = time.monotonic()
        self.failed: list[str] = []
        self.refused: set[str] = set()

    def is_connected(self) -> bool:
        return self.run("get-state", timeout=10)[1].strip() == b"device"

    def run(self, *args: str, timeout: float) -> tuple[bool, bytes]:
        try:
            done = subprocess.run([self.adb, "-s", self.serial, *args], capture_output=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            return False, b""
        return done.returncode == 0, done.stdout

    def raw(self, *args: str, timeout: float = 60) -> bytes:
        """An empty answer of a lost link must not look like an answer of the device."""
        succeeded, output = self.run(*args, timeout=timeout)
        if not succeeded and not self.is_connected():
            sys.exit("LINK LOST: adb does not answer, so this run proves nothing. Prefer USB")
        return output

    def sh(self, command: str) -> str:
        return self.raw("shell", command).decode("utf-8", "replace")

    def log(self, *parts: object) -> None:
        print(f"{time.monotonic() - self.started:6.1f}", *parts, flush=True)

    def check(self, name: str, passed: bool, details: object = "") -> None:
        self.log("PASS" if passed else "FAIL", name, details)
        if not passed:
            self.failed.append(name)

    def command(self, name: str, extra: str = "") -> str:
        answer = self.sh(f"am broadcast -a dev.wakemesh.debug.{name} {extra} -n {RECEIVER}")
        found = re.search(r'data="([^"]*)"', answer)
        return found[1] if found else "NO ANSWER"

    def state(self) -> str:
        return self.command("STATE")

    def prepare(self) -> None:
        """Changes nothing on a device that has alarms, then makes sure that nothing can ring aloud."""
        before = self.state()
        if "readiness=NOTHING_PLANNED" not in before or IDLE not in before:
            sys.exit(f"Another alarm is planned or rings, finish it first: {before}")
        if "sound=SILENT" not in before:
            self.output("SILENT")
        self.refused = self.refused_audio()

    def output(self, name: str) -> None:
        self.command(name)
        time.sleep(2)
        if f"sound={name}" not in self.state():
            sys.exit(f"The mode {name} is not confirmed")

    def notice(self, is_shown: bool) -> None:
        """Another notification of the app: Android groups the ring with it and may silence both."""
        name = "a notice beside the ring" if is_shown else "the notice is removed"
        self.check(name, self.command("NOTICE" if is_shown else "NOTICE_OFF") == "DONE")

    def ring_soon(self, seconds: int) -> None:
        self.check("alarm saved", self.command("RING_SOON", f"--el lead_sec {seconds}") == "SAVED", self.clock())

    def wait_state(self, text: str, limit: float) -> bool:
        end = time.monotonic() + limit
        while time.monotonic() < end:
            if text in self.state():
                return True
            time.sleep(1)
        return False

    def expect_ring(self, name: str, limit: float = RING_LIMIT_SEC) -> None:
        """Only watches the system until the ring: a command would start the core and hide a missed wake-up."""
        end = time.monotonic() + limit
        while not self.ring_service_is_on() and time.monotonic() < end:
            time.sleep(1)
        self.check(name, self.ring_service_is_on(), f"device time {self.clock()}")
        self.check("the player plays", self.wait_state("mode=RINGING", 5) and self.wait_state(PLAYING, 10), self.state())
        refused = self.refused_audio() - self.refused
        self.check("the system does not mute the ring", not refused, "; ".join(sorted(refused)))

    def refused_audio(self) -> set[str]:
        """Android 17 mutes a player in the background without an error. "Would be" only tells about later rules."""
        lines = re.findall(r"[^\n]*AudioHardening[^\n]*" + re.escape(PACKAGE) + r"[^\n]*", self.sh("dumpsys audio"))
        return {line.strip() for line in lines if "would be" not in line}

    def alarm_volume(self) -> tuple[int, int]:
        """The present and the largest alarm volume."""
        found = re.search(r"volume is (\d+) in range \[\d+\.\.(\d+)\]", self.sh("cmd media_session volume --stream 4 --get"))
        if not found:
            sys.exit("The alarm volume is unknown")
        return int(found[1]), int(found[2])

    def clock(self) -> str:
        return self.sh("date +%T").strip()

    def pid(self, process: str) -> str:
        return self.sh(f"pidof {process}").strip()

    def focus(self) -> str:
        found = re.search(r"mCurrentFocus=(.*)", self.sh("dumpsys window"))
        return found[1].strip() if found else "?"

    def wait_ring_screen(self) -> None:
        """A cold start of the screen takes up to 8 s on an emulator."""
        end = time.monotonic() + SHOWN_AGAIN_SEC
        while "RingActivity" not in self.focus() and time.monotonic() < end:
            time.sleep(1)
        time.sleep(2)

    def is_locked(self) -> bool:
        return "isKeyguardShowing=true" in self.sh("dumpsys window")

    def key(self, code: int) -> None:
        self.sh(f"input keyevent {code}")

    def screen(self) -> str:
        return self.raw("exec-out", "uiautomator", "dump", "/dev/tty").decode("utf-8", "replace")

    def texts(self) -> list[str]:
        return re.findall(r'(?:text|content-desc)="([^"]+)"', self.screen())

    def offers(self, *words: str) -> bool:
        """The button of the snooze also tells its length."""
        texts = self.texts()
        return all(any(text.startswith(word) for text in texts) for word in words)

    def tap(self, word: str) -> bool:
        bounds = r'[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
        found = re.search(rf'text="{word}[^"]*"' + bounds, self.screen())
        if not found:
            return False
        left, top, right, bottom = map(int, found.groups())
        self.sh(f"input tap {(left + right) // 2} {(top + bottom) // 2}")
        time.sleep(2)
        return True

    def press(self, word: str, expected: str) -> None:
        tapped = self.tap(word)
        state = self.state()
        self.check(f"{word} works", tapped and reached(state, expected), state)

    def open_app(self) -> None:
        self.key(KEY_WAKE)
        self.sh(f"am start -n {MAIN}")
        time.sleep(4)

    def timers(self) -> int:
        return len(re.findall(r"RTC_WAKEUP #\d+: Alarm\{[^\n]*" + re.escape(PACKAGE), self.sh("dumpsys alarm")))

    def ring_service_is_on(self) -> bool:
        return "isForeground=true" in self.sh(f"dumpsys activity services {PACKAGE}")


def snooze_and_stop_on_keyguard(device: Device) -> None:
    device.expect_ring("rings")
    asked = time.monotonic()
    while "RingActivity" not in device.focus() and time.monotonic() - asked < 10:
        time.sleep(0.3)
    shown = "RingActivity" in device.focus() and device.is_locked()
    device.check("ring screen above the keyguard", shown, f"{time.monotonic() - asked:.1f} s after the ring")
    device.press("Snooze", "mode=SNOOZED")
    device.expect_ring("rings again after the snooze", 90)
    device.press("Stop", IDLE)
    device.check("still locked", device.is_locked())


def ring(device: Device) -> None:
    """T11, T20: a ring above the keyguard, snoozed and stopped without the PIN. Leaves the screen locked."""
    device.prepare()
    device.ring_soon(20)
    device.key(KEY_HOME)
    device.key(KEY_SLEEP)
    snooze_and_stop_on_keyguard(device)


def ramp(device: Device) -> None:
    """T18: a ring in the background raises the alarm volume to the maximum and gives it back. Nothing is heard."""
    device.prepare()
    before, largest = device.alarm_volume()
    if before == largest:
        sys.exit("The alarm volume is at the maximum already: nothing can grow")
    device.output("RAMP")
    try:
        device.ring_soon(20)
        device.key(KEY_HOME)
        device.key(KEY_SLEEP)
        device.expect_ring("rings")
        started = time.monotonic()
        levels = [device.alarm_volume()[0]]
        while levels[-1] < largest and time.monotonic() - started < RAMP_LIMIT_SEC:
            time.sleep(1)
            levels.append(device.alarm_volume()[0])
        grows = levels[-1] == largest and levels == sorted(levels)
        device.check("the volume grows to the maximum", grows, f"{levels} in {time.monotonic() - started:.0f} s")
        refused = device.refused_audio() - device.refused
        device.check("the system refuses neither the volume nor the focus", not refused, "; ".join(sorted(refused)))
        device.wait_ring_screen()
        device.press("Stop", IDLE)
        device.check("the volume is back", device.alarm_volume()[0] == before, device.alarm_volume())
    finally:
        device.output("SILENT")


def lock(device: Device) -> None:
    """T11: the ring screen comes back to the lock screen after Home and Back. Leaves the screen locked."""
    device.prepare()
    device.notice(True)
    device.ring_soon(15)
    device.key(KEY_HOME)
    device.key(KEY_SLEEP)
    device.expect_ring("rings")
    device.wait_ring_screen()
    for name, key, limit in (("Home", KEY_HOME, SHOWN_AGAIN_SEC), ("Back", KEY_BACK, REOPENED_AGAIN_SEC)):
        device.check(f"before {name}: Stop above the keyguard", device.offers("Stop") and device.is_locked(), device.focus())
        device.key(key)
        time.sleep(1)
        left = "RingActivity" not in device.focus()
        pressed = time.monotonic()
        while "RingActivity" not in device.focus() and time.monotonic() - pressed < limit:
            device.key(KEY_WAKE)
            time.sleep(0.5)
        back = left and "RingActivity" in device.focus() and device.is_locked()
        device.check(f"{name}: the ring screen comes back", back, f"{time.monotonic() - pressed:.1f} s")
    device.key(KEY_SLEEP)
    # Longer than the pause, which would otherwise hide a screen that lights up by itself.
    time.sleep(REOPENED_AGAIN_SEC)
    device.check("a display turned off stays off", "mWakefulness=Awake" not in device.sh("dumpsys power"))
    device.key(KEY_WAKE)
    time.sleep(2)
    device.press("Stop", IDLE)
    device.check("still locked", device.is_locked())
    device.notice(False)


def reboot(device: Device) -> None:
    """T08: a ring before the first unlock. Needs a USB serial. Leaves the device before the first unlock."""
    if ":" in device.serial:
        sys.exit("Use a USB serial: adb over Wi-Fi does not survive a reboot")
    device.prepare()
    device.ring_soon(REBOOT_LEAD_SEC)
    device.run("reboot", timeout=60)
    time.sleep(8)
    end = time.monotonic() + 200
    while device.run("shell", "getprop sys.boot_completed", timeout=10)[1].strip() != b"1":
        if time.monotonic() > end:
            sys.exit("The device has not come back over USB")
        time.sleep(2)
    device.log("boot completed at", device.clock())
    device.check("before the first unlock", "RUNNING_LOCKED" in device.sh("dumpsys user"))
    # No command to the app until the ring: it must plan the alarm by itself after the boot.
    end = time.monotonic() + 40
    while device.timers() == 0 and time.monotonic() < end:
        time.sleep(1)
    device.check("the timer is set without the app being asked", device.timers() >= 1, device.clock())
    snooze_and_stop_on_keyguard(device)
    device.log("Now unlock the device, run `state` and restore adb over Wi-Fi if you use it")


def permissions(device: Device) -> None:
    """T07: exact alarms cannot be revoked, then Force Stop. The screen must be unlocked."""
    device.prepare()
    device.ring_soon(75)
    device.check("armed", device.timers() >= 1 and "readiness=READY" in device.state())
    try:
        device.sh(f"appops set {PACKAGE} SCHEDULE_EXACT_ALARM deny")
        time.sleep(3)
        # USE_EXACT_ALARM has no switch in the settings.
        device.check("a revocation changes nothing", device.timers() >= 1 and "readiness=READY" in device.state())
    finally:
        device.sh(f"appops set {PACKAGE} SCHEDULE_EXACT_ALARM default")
    device.sh(f"am force-stop {PACKAGE}")
    time.sleep(2)
    device.check("force stop: nothing runs", not device.pid(PACKAGE) and not device.pid(CORE), f"timers {device.timers()}")
    device.open_app()
    device.check("opening the app arms again", device.timers() >= 1 and "readiness=READY" in device.state())
    device.expect_ring("rings after the force stop")
    device.press("Stop", IDLE)


def remove_ui(device: Device) -> None:
    device.key(KEY_HOME)
    for task in set(re.findall(r"\* Task\{\w+ #(\d+)[^\n]*wakemesh", device.sh("dumpsys activity activities"))):
        device.sh(f"am stack remove {task}")
    ui = device.pid(PACKAGE)
    if ui:
        device.sh(f"run-as {PACKAGE} kill -9 {ui}")
    time.sleep(2)


def dark(device: Device) -> None:
    """T06: death of the core during a ring with the screen off. Leaves the screen locked."""
    device.prepare()
    device.ring_soon(15)
    device.key(KEY_HOME)
    device.expect_ring("rings")
    remove_ui(device)
    for _ in range(3):
        device.key(KEY_SLEEP)
        time.sleep(2)
        if "mWakefulness=Awake" not in device.sh("dumpsys power"):
            break
        # Stock Android opens the ring screen itself when the display of an unlocked device goes off.
    device.sh(f"run-as {PACKAGE} kill -9 {device.pid(PACKAGE)}")
    time.sleep(1)
    device.log("on external power" if "powered: true" in device.sh("dumpsys battery") else "on battery")
    device.check("the screen is off", "mWakefulness=Awake" not in device.sh("dumpsys power"))
    device.check("no UI process", not device.pid(PACKAGE))
    old = device.pid(CORE)
    killed = time.monotonic()
    device.sh(f"run-as {PACKAGE} kill -9 {old}")
    back = False
    while not back and time.monotonic() - killed < RETURN_LIMIT_SEC:
        back = device.pid(CORE) not in ("", old) and device.ring_service_is_on()
    device.check("the ring is back", back, f"{time.monotonic() - killed:.1f} s")
    device.check("the player plays", device.wait_state(PLAYING, 10))
    device.wait_ring_screen()
    lit = "RingActivity" in device.focus() and "mWakefulness=Awake" in device.sh("dumpsys power")
    device.check("the ring screen is above the keyguard", lit and device.is_locked(), device.focus())
    device.press("Stop", IDLE)
    if not reached(device.state(), IDLE):
        device.log("STILL RINGING, silently. Open the app and press Stop")


def processes(device: Device) -> None:
    """T06: death of the UI, then of the core, during a ring. The screen must be unlocked."""
    device.prepare()
    device.open_app()
    device.ring_soon(15)
    device.expect_ring("rings")
    core = device.pid(CORE)
    remove_ui(device)
    state = device.state()
    survived = PLAYING in state and device.pid(CORE) == core and not device.pid(PACKAGE)
    device.check("the ring survives the UI", survived, state)
    for attempt in range(1, CORE_DEATHS + 1):
        old = device.pid(CORE)
        # A living UI would bind to the core and start it, which is not the recovery of the system.
        device.check(f"core death {attempt}: no UI process", not device.pid(PACKAGE))
        killed = time.monotonic()
        device.sh(f"run-as {PACKAGE} kill -9 {old}")
        back = False
        # No STATE here: the command itself would start the process.
        while not back and time.monotonic() - killed < RETURN_LIMIT_SEC:
            back = device.pid(CORE) not in ("", old) and device.ring_service_is_on()
        details = f"{time.monotonic() - killed:.1f} s"
        device.check(f"core death {attempt}: the ring is back", back and not device.pid(PACKAGE), details)
        device.check(f"core death {attempt}: the player plays", device.wait_state(PLAYING, 10))
    device.open_app()
    device.press("Stop", IDLE)


@contextmanager
def appear_on_top(device: Device, is_allowed: bool) -> Iterator[None]:
    """The owner's switch "Appear on top". It gets its old value back."""
    found = re.search(r"SYSTEM_ALERT_WINDOW: (\w+)", device.sh(f"appops get {PACKAGE} SYSTEM_ALERT_WINDOW"))
    device.sh(f"appops set {PACKAGE} SYSTEM_ALERT_WINDOW {'allow' if is_allowed else 'deny'}")
    try:
        yield
    finally:
        restore = f"appops set {PACKAGE} SYSTEM_ALERT_WINDOW {found[1] if found else 'default'}"
        if not device.run("shell", restore, timeout=20)[0]:
            device.log("NOT RESTORED. Run: adb shell", restore)


def notification_over_launcher(device: Device) -> None:
    device.key(KEY_WAKE)
    device.key(KEY_HOME)
    device.check("the screen is unlocked", not device.is_locked())
    device.notice(True)
    device.ring_soon(15)
    device.expect_ring("rings")
    other_in_front = not device.is_locked() and PACKAGE not in device.focus()
    device.check("still unlocked, another app in front", other_in_front, device.focus())
    if not device.offers("Stop", "Snooze"):
        # One UI takes the small notification away after about 5 s, so it must come back by itself.
        time.sleep(10)
        # It is not in the dump of the active window, so the touches go to its place.
        bar = re.search(r"StatusBar\}:.*?frame=\[0,0\]\[(\d+),(\d+)\]", device.sh("dumpsys window windows"), re.S)
        device.check("the status bar is found", bar is not None)
        end = time.monotonic() + SHOWN_AGAIN_SEC
        while bar and "RingActivity" not in device.focus() and time.monotonic() < end:
            device.sh(f"input tap {int(bar[1]) // 2} {int(bar[2]) * 2}")
            time.sleep(1)
    shown = device.offers("Stop", "Snooze")
    device.check("Stop and Snooze by a touch on the notification", shown, device.focus())
    if not shown:
        device.open_app()
    device.press("Stop", IDLE)
    device.notice(False)
    device.key(KEY_HOME)


def unlocked(device: Device) -> None:
    """Without "Appear on top" the notification stays within reach and opens Stop and Snooze. The screen must be unlocked."""
    device.prepare()
    with appear_on_top(device, False):
        notification_over_launcher(device)


def over_app(device: Device) -> None:
    """With "Appear on top" the ring screen opens over another app and comes back after Home. The screen must be unlocked."""
    device.prepare()
    device.key(KEY_WAKE)
    device.check("the screen is unlocked", not device.is_locked())
    with appear_on_top(device, True):
        device.ring_soon(15)
        device.sh("am start -a android.settings.SETTINGS")
        device.expect_ring("rings")
        device.wait_ring_screen()
        device.check("the ring screen is over the app", "RingActivity" in device.focus(), device.focus())
        device.check("Stop and Snooze are there", device.offers("Stop", "Snooze"))
        device.key(KEY_HOME)
        left = time.monotonic()
        time.sleep(3)
        device.check("Home leaves it", "RingActivity" not in device.focus(), device.focus())
        while "RingActivity" not in device.focus() and time.monotonic() - left < REOPENED_AGAIN_SEC:
            time.sleep(1)
        device.check("it comes back", "RingActivity" in device.focus(), f"{time.monotonic() - left:.0f} s after Home")
        time.sleep(1)
        device.press("Stop", IDLE)
        time.sleep(SHOWN_AGAIN_SEC)
        device.check("it is gone after Stop", "RingActivity" not in device.focus(), device.focus())
    device.key(KEY_HOME)


def service(device: Device) -> None:
    """A refused startForeground must not lose the ring: it is repeated until the system allows it."""
    device.prepare()
    try:
        device.sh(f"appops set {PACKAGE} START_FOREGROUND deny")
        denied = "deny" in device.sh(f"appops get {PACKAGE} START_FOREGROUND")
        device.check("the foreground service is denied", denied)
        device.ring_soon(15)
        # STATE may start a dead core, but here only the refusal is watched, not the wake-up.
        device.check("the ring goes on without a sound", device.wait_state("mode=RINGING", RING_LIMIT_SEC), device.clock())
        core = device.pid(CORE)
        time.sleep(RETURN_LIMIT_SEC)
        state = device.state()
        device.check("still ringing after a repetition", "mode=RINGING" in state and "playing=0" in state, state)
        device.check("the core has not crashed", bool(core) and device.pid(CORE) == core)
        device.check("no foreground service", not device.ring_service_is_on())
    finally:
        restore = f"appops set {PACKAGE} START_FOREGROUND default"
        if not device.run("shell", restore, timeout=20)[0]:
            device.log("NOT RESTORED, later rings are silent. Run: adb shell", restore)
    allowed = time.monotonic()
    device.check("allowed: the player plays", device.wait_state(PLAYING, RETURN_LIMIT_SEC), f"{time.monotonic() - allowed:.1f} s")
    device.check("allowed: the service is on", device.ring_service_is_on())
    device.open_app()
    device.press("Stop", IDLE)


def moved(device: Device) -> None:
    """An alarm that was stopped and then moved to a later time rings again. The screen must be unlocked."""
    device.prepare()
    device.ring_soon(15)
    device.expect_ring("rings")
    device.open_app()
    device.press("Stop", IDLE)
    answer = device.command("MOVE_LAST", "--el lead_sec 15")
    device.check("the move is saved", answer == "SAVED", f"{answer} {device.clock()}")
    device.expect_ring("rings at the new time")
    device.press("Stop", IDLE)


def shows_private(device: Device) -> bool:
    return bool(PRIVATE_TEXTS & set(device.texts()))


def private_records(device: Device) -> list[str]:
    """Only the living screens: the system also remembers the source of the last orientation."""
    return re.findall(r"Hist +#\d+: (ActivityRecord\{\S+ \S+ \S+PrivateActivity)", device.sh("dumpsys activity activities"))


def asks_for_confirmation(device: Device) -> bool:
    """Opens the private screen from the clock and waits for the system dialog."""
    if not device.tap("Unlock"):
        return False
    end = time.monotonic() + 15
    while "BiometricPrompt" not in device.focus() and time.monotonic() < end:
        time.sleep(0.5)
    # The focus jumps between windows while the dialog slides in.
    time.sleep(2)
    return "BiometricPrompt" in device.focus() and not shows_private(device)


def confirm_with_pin(device: Device) -> float:
    """Returns the moment of the confirmation."""
    pin = os.environ.get("WM_PIN", "")
    if not pin.isdigit():
        sys.exit("Set WM_PIN to the PIN of the test device")
    time.sleep(1)
    if "BiometricPrompt" not in device.focus():
        device.check("the dialog is there for the PIN", False, device.focus())
        return time.monotonic()
    device.sh(f"input text {pin}")
    device.key(KEY_ENTER)
    confirmed = time.monotonic()
    time.sleep(3)
    return confirmed


def foreign(device: Device) -> None:
    """T11: a cancelled confirmation and intents of other applications reveal nothing. The screen must be unlocked."""
    device.prepare()
    device.open_app()
    device.check("asks for a confirmation", asks_for_confirmation(device), device.focus())
    device.check("the private screen waits behind the dialog", bool(private_records(device)))
    # Back goes to the dialog only: a screen left behind it must close by itself.
    for _ in range(3):
        if "BiometricPrompt" not in device.focus():
            break
        device.key(KEY_BACK)
        time.sleep(1.5)
    end = time.monotonic() + 5
    while (left := private_records(device)) and time.monotonic() < end:
        time.sleep(1)
    device.check("cancelled: back to the clock", "MainActivity" in device.focus() and not shows_private(device), device.focus())
    device.check("cancelled: no private screen is left", not left, left)
    # An explicit VIEW reaches the only exported screen even without a filter for links.
    link = "-a android.intent.action.VIEW -d wakemesh://alarms/1"
    extras = "--es alarmId 1 --ez unlocked true --es session 1"
    for start in ("running", "cold"):
        if start == "cold":
            remove_ui(device)
            device.check("the UI process is gone", not device.pid(PACKAGE))
        device.sh(f"am start -n {MAIN} {link} {extras}")
        time.sleep(4)
        shown = "MainActivity" in device.focus() and "Unlock" in device.texts() and not shows_private(device)
        shown = shown and not private_records(device)
        device.check(f"a foreign intent opens only the clock, {start} start", shown, device.focus())
    unresolved = "unable to resolve" in device.sh(f"am start {link} -p {PACKAGE} 2>&1").lower()
    device.check("a link has no handler", unresolved)
    for name in ("PrivateActivity", "RingActivity"):
        answer = device.sh(f"am start -n {PACKAGE}/dev.wakemesh.app.{name} {link} {extras} 2>&1")
        device.check(f"{name} is closed to others", "Permission Denial" in answer)
    device.key(KEY_HOME)


def require_emulator(device: Device) -> None:
    if device.sh("getprop ro.kernel.qemu; getprop ro.boot.qemu").split()[:1] != ["1"]:
        sys.exit("This check changes the settings of the device, so it runs on an emulator only")


def restore_settings(device: Device, table: str, before: dict[str, str]) -> None:
    for name, value in before.items():
        is_unset = value in ("", "null")
        restore = f"settings delete {table} {name}" if is_unset else f"settings put {table} {name} {value}"
        if not device.run("shell", restore, timeout=20)[0]:
            device.log("NOT RESTORED. Run: adb shell", restore)


def talkback(device: Device) -> None:
    """T20: TalkBack names Snooze and Stop and presses them. Emulator with Google services, see README.md."""
    require_emulator(device)
    service = "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"

    def touch(at: tuple[int, int], times: int, mark: str) -> bool:
        """
        Touches of `input` pass by TalkBack, those of the emulator console do not. A slow emulator sometimes
        loses a gesture before TalkBack: only then, without the mark in its log, the gesture is repeated.
        """
        for _ in range(3):
            device.sh("logcat -c")
            for down in (1, 0) * times:
                device.run("emu", "event", "mouse", str(at[0]), str(at[1]), "0", str(down), timeout=10)
            time.sleep(3)
            if mark in device.sh("logcat -d"):
                return True
            device.log("TalkBack has not noticed the gesture:", mark)
        return False

    def read_and_press(word: str, expected: str) -> None:
        found = re.search(rf'text="{word}[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', device.screen())
        if not found:
            return device.check(f"{word} is on the screen", False)
        left, top, right, bottom = map(int, found.groups())
        at = (left + right) // 2, (top + bottom) // 2
        # The dump of the screen has suspended TalkBack.
        time.sleep(12)
        device.check(f"TalkBack notices a touch on {word}", touch(at, 1, "actionType=HOVER_ENTER"))
        said = re.findall(r"ttsOutput= ?(\S.*?)  +queueMode", device.sh("logcat -d"))
        device.check(f"{word} is named as a button", any(re.match(rf"{word}\b.*\. Button", text) for text in said), said)
        device.check(f"one touch does not press {word}", "mode=RINGING" in device.state())
        device.check(f"TalkBack notices a double tap on {word}", touch(at, 2, "GESTURE_DOUBLE_TAP"))
        state = device.state()
        device.check(f"{word} by a double tap", reached(state, expected), state)

    device.prepare()
    names = ("enabled_accessibility_services", "accessibility_enabled")
    before = {name: device.sh(f"settings get secure {name}").strip() for name in names}
    device.ring_soon(15)
    device.key(KEY_HOME)
    device.key(KEY_SLEEP)
    try:
        device.sh(f"settings put secure enabled_accessibility_services {service}; settings put secure accessibility_enabled 1")
        device.expect_ring("rings")
        device.wait_ring_screen()
        read_and_press("Snooze", "mode=SNOOZED")
        device.expect_ring("rings again after the snooze", 90)
        device.wait_ring_screen()
        read_and_press("Stop", IDLE)
    finally:
        restore_settings(device, "secure", before)


def rotation(device: Device) -> None:
    """T11: a rotation neither opens nor keeps a session. Turns the screen: emulator only. Needs WM_PIN."""
    require_emulator(device)
    device.prepare()
    names = ("user_rotation", "accelerometer_rotation")
    before = {name: device.sh(f"settings get system {name}").strip() for name in names}

    def turn(to: int) -> None:
        device.sh(f"settings put system user_rotation {to}")
        time.sleep(3)
        turned = f"mCurrentRotation=ROTATION_{to * 90}" in device.sh("dumpsys window displays")
        device.check(f"turned to {to * 90}", turned)

    try:
        device.sh("settings put system accelerometer_rotation 0; settings put system user_rotation 0")
        device.open_app()
        device.check("asks for a confirmation", asks_for_confirmation(device), device.focus())
        turn(1)
        device.check("turned while asking: the dialog stays", "BiometricPrompt" in device.focus(), device.focus())
        confirm_with_pin(device)
        device.check("opens after the PIN", shows_private(device), device.focus())
        turn(0)
        device.check("turned while open: the same visit goes on", shows_private(device))
        device.key(KEY_HOME)
        time.sleep(1)
        turn(1)
        device.open_app()
        device.check("turned while hidden: asks again", asks_for_confirmation(device))
        opened = confirm_with_pin(device)
        device.check("opens again", shows_private(device))
        time.sleep(max(0.0, LATE_TURN_SEC - (time.monotonic() - opened)))
        turn(0)
        device.check("still open after a late turn", shows_private(device))
        while "MainActivity" not in device.focus() and time.monotonic() - opened < 70:
            time.sleep(1)
        # A turn that counted as an activity would give the session its whole idle time again.
        waited = time.monotonic() - opened
        in_time = "MainActivity" in device.focus() and waited < LATE_TURN_SEC + IDLE_SEC - 5
        device.check("a turn does not prolong the session", in_time, f"closed {waited:.0f} s after the PIN")
    finally:
        restore_settings(device, "system", before)
        device.key(KEY_HOME)


def private(device: Device) -> None:
    """T11: the private screen. The screen must be unlocked, the PIN comes from WM_PIN."""
    def is_open() -> bool:
        return shows_private(device)

    def confirm() -> None:
        confirm_with_pin(device)

    device.prepare()
    device.open_app()
    device.check("asks for a confirmation", asks_for_confirmation(device), device.focus())
    device.check("not exported", "Permission Denial" in device.sh(f"am start -n {PRIVATE} 2>&1"))
    confirm()
    device.check("opens after the PIN", is_open())
    windows = device.sh("dumpsys window windows").split("Window #")
    shown = [window for window in windows if "PrivateActivity" in window.split("\n", 1)[0]]
    device.check("cannot be captured", bool(shown) and all(is_secure(window) for window in shown))
    device.key(KEY_RECENTS)
    time.sleep(2)
    device.key(KEY_HOME)
    time.sleep(2)
    device.check("gone when hidden", not private_records(device))
    device.open_app()
    device.check("asks again", asks_for_confirmation(device))
    confirm()
    device.check("opens again", is_open())
    idle = time.monotonic()
    while "MainActivity" not in device.focus() and time.monotonic() - idle < 60:
        time.sleep(1)
    closed = "MainActivity" in device.focus()
    device.check("closes when idle", closed, f"{time.monotonic() - idle:.0f} s")
    device.ring_soon(20)
    device.check("asks before the ring", asks_for_confirmation(device))
    confirm()
    device.check("open before the ring", is_open())
    end = time.monotonic() + RING_LIMIT_SEC
    while not device.ring_service_is_on() and time.monotonic() < end:
        device.key(KEY_SHIFT)
        time.sleep(1)
    time.sleep(2)
    in_front = "PrivateActivity" in device.focus()
    device.check("the ring covers the private screen", in_front and device.offers("Stop", "Snooze") and not is_open(), device.focus())
    device.press("Stop", IDLE)
    device.check("the private screen is back", is_open())
    device.key(KEY_HOME)


def state(device: Device) -> None:
    """Prints the public state of the core."""
    device.log(device.state())


def main() -> int:
    every = (
        state, ring, lock, reboot, permissions, processes, dark, unlocked, over_app, service, moved, private, foreign, rotation,
        talkback, ramp,
    )
    checks = {check.__name__: check for check in every}
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("check", choices=checks)
    parser.add_argument("-s", "--serial", required=True, help="adb serial of the chosen test device")
    options = parser.parse_args()
    device = Device(options.serial)
    if not device.is_connected():
        sys.exit("The device does not answer")
    checks[options.check](device)
    device.log("FAILED: " + ", ".join(device.failed) if device.failed else "ALL PASS")
    return 1 if device.failed else 0


if __name__ == "__main__":
    sys.exit(main())
