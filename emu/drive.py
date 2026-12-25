import base64, io, re, subprocess, time, xml.etree.ElementTree as ET
import functools, sys
print = functools.partial(print, flush=True)
T0 = time.time()
def adb(*a, t=30):
    if time.time() - T0 > 420: print("OUT OF TIME", a); sys.exit(0)
    try: return subprocess.run(["adb", *a], capture_output=True, timeout=t).stdout
    except subprocess.TimeoutExpired: print("TIMEOUT", a[:4]); return b""
def ui():
    for _ in range(5):
        adb("shell", "uiautomator", "dump", "/sdcard/u.xml")
        x = adb("exec-out", "cat", "/sdcard/u.xml").decode(errors="replace")
        if "<hierarchy" in x: return ET.fromstring(x[x.index("<hierarchy"):])
        time.sleep(2)
    return ET.fromstring("<hierarchy/>")
def nodes(): return [n.attrib for n in ui().iter("node")]
def tap(n):
    a, b, c, d = map(int, re.findall(r"\d+", n["bounds"])); adb("shell", "input", "tap", str((a+c)//2), str((b+d)//2))
def find(text=None, rid=None):
    for n in nodes():
        if (text and text.lower() in (n["text"] + "|" + n["content-desc"]).lower()) or (rid and n["resource-id"].endswith("/" + rid)): return n
def click(**k):
    for _ in range(6):
        n = find(**k)
        if n: tap(n); time.sleep(2); return True
        time.sleep(2)
    print("NOT FOUND", k); return False
def shot(name):
    png = adb("exec-out", "screencap", "-p")
    print(f"SHOT {name} {base64.b64encode(png).decode()}")
def launch(wait):
    for i in range(4):
        print("START", adb("shell", "am", "start", "-W", "-n", "com.campusbrain.app/.MainActivity", t=60).decode().replace("\n", " / "))
        time.sleep(wait if i == 0 else 6)
        top = adb("shell", "dumpsys activity activities | grep -E 'mResumedActivity|topResumed'").decode()
        print("TOP", top.strip())
        if "campusbrain" in top: return
def texts(tag): print("TEXT", tag, "|", " || ".join(n["text"].replace("\n", " / ") for n in nodes() if n["text"]))
def ask(q):
    click(rid="input"); adb("shell", "input", "text", q.replace(" ", "%s").replace("?", "")); time.sleep(1)
    click(rid="send"); time.sleep(8)
print(adb("install", "-r", "android-app/app/build/outputs/apk/debug/app-debug.apk", t=150).decode())
time.sleep(15); adb("shell", "wm", "size", "720x1520"); adb("shell", "wm", "density", "290"); time.sleep(3)
launch(30)
texts("first launch"); shot("01-first")
click(text="Skip"); time.sleep(3); texts("college ask"); shot("02-college-ask")
ask("what is the minimum attendance percentage"); texts("college answer"); shot("03-college-answer")
click(rid="orgSwitch"); texts("dialog"); shot("04-dialog")
click(text="Jalvetra Pumps"); time.sleep(12); adb("shell", "input", "keyevent", "111"); time.sleep(1); texts("company ask"); shot("05-company-ask")
ask("which products are below the reorder level"); adb("shell", "input", "keyevent", "111"); time.sleep(1); texts("company table"); shot("06-company-table")
ask("how many days of earned leave do I get"); adb("shell", "input", "keyevent", "111"); time.sleep(1); texts("company doc"); shot("07-company-doc")
click(text="Documents"); time.sleep(3); texts("company docs"); shot("08-company-docs")
adb("shell", "am", "force-stop", "com.campusbrain.app"); launch(15)
texts("after restart"); click(rid="orgSwitch"); click(text="College"); time.sleep(8); texts("back to college"); shot("09-back")
