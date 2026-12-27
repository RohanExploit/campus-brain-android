"""Install an APK on the connected Android device, in airplane mode, and ask one
college and one company question through the real screens.

    python3 scripts/phone_check.py app.apk [folder for screenshots]

Exits non-zero if the app does not open, crashes or gives a wrong answer. The two
questions are policy and stock questions, so no student row reaches the log.
"""
import atexit
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

APP = "com.campusbrain.app"
apk = sys.argv[1]
shots = pathlib.Path(sys.argv[2] if len(sys.argv) > 2 else "phone-shots")
shots.mkdir(parents=True, exist_ok=True)


def adb(*args, timeout=30):
    try:
        return subprocess.run(["adb", *args], capture_output=True, timeout=timeout).stdout
    except subprocess.TimeoutExpired:
        print("slow:", *args[:4], flush=True)
        return b""


def fail(why):
    """Stop, with whatever Android recorded about a crash."""
    log = adb("logcat", "-d", "-b", "crash").decode(errors="replace")
    sys.exit(f"FAIL: {why}\n{log[-4000:]}")


def nodes():
    for _ in range(8):
        # Removed first, or a failed dump would show the previous screen.
        adb("shell", "rm", "-f", "/sdcard/ui.xml")
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        xml = adb("exec-out", "cat", "/sdcard/ui.xml").decode(errors="replace")
        if "<hierarchy" in xml:
            root = ET.fromstring(xml[xml.index("<hierarchy"):])
            return [n.attrib for n in root.iter("node")]
        time.sleep(2)
    fail("could not read the screen")


def screen():
    return " | ".join(n["text"].replace("\n", " / ") for n in nodes() if n["text"])


def open_app():
    started = adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity", timeout=90)
    print(started.decode().replace("\n", " / "))


def in_front(screen_nodes):
    return any(n["package"] == APP for n in screen_nodes)


def tap(text=None, rid=None, tries=30):
    for _ in range(tries):
        seen = nodes()
        if not in_front(seen):
            open_app()
        for n in seen:
            label = (n["text"] + "|" + n["content-desc"]).lower()
            if (text and text.lower() in label) or (rid and n["resource-id"].endswith("/" + rid)):
                a, b, c, d = map(int, re.findall(r"\d+", n["bounds"]))
                adb("shell", "input", "tap", str((a + c) // 2), str((b + d) // 2))
                time.sleep(2)
                return
        time.sleep(2)
    fail(f"never saw {text or rid}. Screen: {screen()[:600]}")


def ask(question, name, *expected):
    tap(rid="input")
    adb("shell", "input", "text", question.replace(" ", "%s"))
    time.sleep(1)
    tap(rid="send")
    seen = ""
    asked = time.time()
    # The app reads some fifty lines with its models for one answer. Here every
    # ARM instruction of that is translated, about 100 times slower than an ARM
    # processor runs it. Only a wrong or missing answer is a failure.
    while time.time() - asked < 420:
        time.sleep(3)
        # Escape hides the keyboard, which otherwise covers the answer.
        adb("shell", "input", "keyevent", "111")
        seen = screen()
        if all(e in seen for e in expected):
            break
    (shots / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p"))
    missing = [e for e in expected if e not in seen]
    print(f"{'FAIL' if missing else 'ok'}: {question} ({time.time() - asked:.0f} s)\n    {seen[:700]}")
    if missing:
        fail(f"answer lacks {missing}")


installed = adb("install", "-r", apk, timeout=180).decode().strip()
print(installed)
if "Success" not in installed:
    fail("the app did not install")
info = adb("shell", "dumpsys", "package", APP).decode()
for key in ("versionName", "versionCode", "primaryCpuAbi"):
    print(re.search(rf"{key}=\S+", info).group(0) if key in info else fail("not installed"))


def restore():
    adb("shell", "cmd", "connectivity", "airplane-mode", "disable")
    adb("shell", "wm", "size", "reset")
    adb("shell", "wm", "density", "reset")
    adb("shell", "settings", "delete", "global", "animator_duration_scale")


atexit.register(restore)
adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
if adb("shell", "settings", "get", "global", "airplane_mode_on").strip() != b"1":
    fail("airplane mode did not switch on")
print("ok: airplane mode")

# A smaller screen, because the virtual phone draws every pixel on the CPU.
adb("shell", "wm", "size", "720x1520")
adb("shell", "wm", "density", "290")
# For the same reason the "Looking through the documents" circle stands still:
# drawing it took most of the processor from the answer, 886 seconds in all.
adb("shell", "settings", "put", "global", "animator_duration_scale", "0")
time.sleep(10)
# A phone that has just booted puts its home screen up late, over whatever is
# open. Wait for it, so that it does not cover the app.
for _ in range(20):
    if any("launcher" in n["package"] for n in nodes()):
        break
    time.sleep(3)
for _ in range(5):
    open_app()
    time.sleep(10)
    if in_front(nodes()):
        break
else:
    fail("the app does not stay open")
tap(text="Skip")
ask("what is the minimum attendance percentage", "college", "minimum of 75%")
tap(rid="orgSwitch")
tap(text="Jalvetra Pumps")
for _ in range(20):
    if "Answering for: Jalvetra Pumps" in screen():
        break
    time.sleep(3)
else:
    fail("the app did not switch to the company")
ask("which products are below the reorder level", "company",
    "6 products below the reorder level", "Khet Solar", "Megha 1000", "Khet 300")

# Cold starts: the app once died on most of these, as two threads read the corpus
# at the same moment. One good start proves little.
for start in range(6):
    adb("shell", "am", "force-stop", APP)
    open_app()
    time.sleep(8)
    if not adb("shell", "pidof", APP).strip():
        fail(f"closed by itself after cold start {start + 1}")
print("ok: 6 cold starts")

if APP in adb("logcat", "-d", "-b", "crash").decode(errors="replace"):
    fail("the app crashed")
print("ok: no crash")
