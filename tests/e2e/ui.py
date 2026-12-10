#!/usr/bin/env python3
"""Pequeno auxiliar de UI Automator para o teste ponta a ponta no emulador.
Uso:
  ui.py find REGEX            -> imprime "x y texto" do primeiro elemento cujo texto bate
  ui.py tap REGEX [timeout]   -> espera o elemento e toca nele
  ui.py text REGEX [timeout]  -> espera e imprime o texto do elemento
  ui.py edit N                -> toca no N-ésimo EditText (0 = primeiro)
"""
import re, subprocess, sys, time, xml.etree.ElementTree as ET

def dump():
    subprocess.run(["adb", "shell", "uiautomator", "dump", "/sdcard/ui.xml"], capture_output=True)
    out = subprocess.run(["adb", "shell", "cat", "/sdcard/ui.xml"], capture_output=True, text=True).stdout
    try:
        return ET.fromstring(out[out.find("<?xml"):] if "<?xml" in out else out)
    except ET.ParseError:
        return None

def center(node):
    a, b = re.findall(r"\[(\d+),(\d+)\]", node.get("bounds"))
    return (int(a[0]) + int(b[0])) // 2, (int(a[1]) + int(b[1])) // 2

def find(rx):
    root = dump()
    if root is None:
        return None
    r = re.compile(rx, re.I)
    for n in root.iter("node"):
        t = n.get("text") or n.get("content-desc") or ""
        if r.search(t):
            return n
    return None

def wait(rx, timeout):
    end = time.time() + timeout
    while time.time() < end:
        n = find(rx)
        if n is not None:
            return n
        time.sleep(1)
    return None

def tap(x, y):
    subprocess.run(["adb", "shell", "input", "tap", str(x), str(y)])

cmd = sys.argv[1]
if cmd in ("find", "tap", "text"):
    n = wait(sys.argv[2], float(sys.argv[3]) if len(sys.argv) > 3 else 1)
    if n is None:
        print("NOT_FOUND", sys.argv[2]); sys.exit(1)
    x, y = center(n)
    if cmd == "tap":
        tap(x, y)
    print(n.get("text") if cmd == "text" else f"{x} {y} {n.get('text')}")
elif cmd == "edit":
    root = dump()
    edits = [n for n in root.iter("node") if n.get("class") == "android.widget.EditText"]
    x, y = center(edits[int(sys.argv[2])])
    tap(x, y)
    print(x, y)
