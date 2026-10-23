"""Tiny adb UI driver: ui.py dump | tap TEXT [n] | type TEXT | key CODE | shot NAME | wait TEXT [secs]"""
import os, re, subprocess, sys, time, xml.etree.ElementTree as ET
ADB = os.path.expanduser("~/Android/Sdk/platform-tools/adb")
SHOTS = sys.argv[0].rsplit("/scripts/", 1)[0] + "/shots"

def sh(*a): return subprocess.run([ADB, *a], capture_output=True, text=True).stdout

def nodes():
    for _ in range(5):
        sh("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        try:
            root = ET.fromstring(sh("exec-out", "cat", "/sdcard/ui.xml")); break
        except ET.ParseError:
            time.sleep(1)
    else:
        return []
    out = []
    for n in root.iter("node"):
        t = n.get("text") or n.get("content-desc") or ""
        b = list(map(int, re.findall(r"\d+", n.get("bounds"))))
        out.append((t, b, n.get("class"), n.get("clickable") == "true"))
    return out

def find(text, idx=0):
    hits = [n for n in nodes() if text in n[0]]
    if len(hits) <= idx: return None
    return hits[idx]

cmd = sys.argv[1]
if cmd == "dump":
    for t, b, c, _ in nodes():
        if t.strip(): print(f"{b} {t}")
elif cmd == "tap":
    n = find(sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else 0)
    if not n: sys.exit(f"not found: {sys.argv[2]}")
    b = n[1]; sh("shell", "input", "tap", str((b[0]+b[2])//2), str((b[1]+b[3])//2)); print("tapped", n[0][:40])
elif cmd == "type":
    sh("shell", "input", "text", sys.argv[2].replace(" ", "%s"))
elif cmd == "key":
    sh("shell", "input", "keyevent", sys.argv[2])
elif cmd == "shot":
    with open(f"{SHOTS}/{sys.argv[2]}.png", "wb") as f:
        f.write(subprocess.run([ADB, "exec-out", "screencap", "-p"], capture_output=True).stdout)
    print(f"{SHOTS}/{sys.argv[2]}.png")
elif cmd == "wait":
    end = time.time() + (float(sys.argv[3]) if len(sys.argv) > 3 else 15)
    while time.time() < end:
        if find(sys.argv[2]): print("found", sys.argv[2]); sys.exit(0)
        time.sleep(1)
    sys.exit(f"timeout waiting for {sys.argv[2]}")
