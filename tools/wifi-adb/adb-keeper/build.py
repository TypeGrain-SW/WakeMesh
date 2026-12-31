"""Builds adb-keeper.apk with the Android build tools only.   python -I build.py [OUTPUT_DIR]"""
import os
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
BUILD_TOOLS, PLATFORM = "36.0.0", "android-36"
PASSWORD = "android"


def java_home() -> Path:
    """keytool is often missing on PATH, even when java is there."""
    shown = subprocess.run(["java", "-XshowSettings:properties", "-version"], capture_output=True, text=True).stderr
    return Path(next(line.split("=", 1)[1].strip() for line in shown.splitlines() if "java.home =" in line))


def main() -> None:
    sdk = Path(os.environ.get("ANDROID_HOME") or Path.home() / "AppData/Local/Android/Sdk")
    tools, jar = sdk / "build-tools" / BUILD_TOOLS, sdk / "platforms" / PLATFORM / "android.jar"
    out = Path(sys.argv[1] if len(sys.argv) > 1 else HERE / "build").resolve()
    out.mkdir(parents=True, exist_ok=True)
    classes, raw, aligned, apk = out / "classes", out / "raw.apk", out / "aligned.apk", out / "adb-keeper.apk"
    shutil.rmtree(classes, ignore_errors=True)

    def run(*command: object) -> None:
        subprocess.run([str(part) for part in command], check=True)

    run(shutil.which("aapt2", path=str(tools)), "link", "-I", jar, "--manifest", HERE / "AndroidManifest.xml", "-o", raw)
    run("javac", "--release", "17", "-Xlint:-options", "-cp", jar, "-d", classes, *HERE.glob("src/**/*.java"))
    run("java", "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8", "--release", "--min-api", "33",
        "--lib", jar, "--output", out, *classes.glob("**/*.class"))
    with zipfile.ZipFile(raw, "a", zipfile.ZIP_DEFLATED) as archive:
        archive.write(out / "classes.dex", "classes.dex")
    run(shutil.which("zipalign", path=str(tools)), "-f", "4", raw, aligned)
    # A throwaway key: another key only means that the old helper must be uninstalled first.
    key = out / "test.keystore"
    if not key.exists():
        run(java_home() / "bin/keytool", "-genkeypair", "-keystore", key, "-storepass", PASSWORD, "-alias", "test", "-keyalg", "RSA",
            "-validity", "10000", "-dname", "CN=adb-keeper test key")
    run("java", "-jar", tools / "lib/apksigner.jar", "sign", "--ks", key, "--ks-pass", f"pass:{PASSWORD}", "--out", apk, aligned)
    print(apk)


if __name__ == "__main__":
    main()
