#!/usr/bin/env python3
import argparse
import re
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as tree
from pathlib import Path

POLL = 1.0
ERRORS = re.compile(
    r"couldn.t|could not|failed|error|not found|went wrong|can.t be sent",
    re.IGNORECASE,
)


def adb(*args, check=False):
    result = subprocess.run(["adb", *args], capture_output=True, text=True)
    if check and result.returncode != 0:
        sys.exit(result.stderr.strip() or result.stdout.strip())
    return result.stdout


def shell(command):
    return adb("shell", command)


def current_user():
    return int(shell("am get-current-user").strip())


def awake():
    return "mWakefulness=Awake" in shell("dumpsys power | grep mWakefulness=")


def wake():
    for _ in range(10):
        shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; svc power stayon true")
        if awake():
            return
        time.sleep(1)
    sys.exit("screen stays asleep")


def switch(user):
    if current_user() != user:
        shell(f"am switch-user {user}")
        deadline = time.time() + 30
        while current_user() != user or "RUNNING_UNLOCKED" not in shell(
            f"am get-started-user-state {user}"
        ):
            if time.time() > deadline:
                sys.exit(f"could not switch to user {user}")
            time.sleep(POLL)
    shell(f"settings put --user {user} system screen_off_timeout 1800000")
    wake()


def nodes():
    for _ in range(3):
        shell("uiautomator dump /sdcard/ui.xml >/dev/null 2>&1")
        dump = shell("cat /sdcard/ui.xml")
        if dump.startswith("<?xml"):
            return list(tree.fromstring(dump).iter("node"))
        time.sleep(0.5)
    return []


def labels(node):
    return [node.get("text"), node.get("content-desc"), node.get("resource-id")]


def matches(node, wanted, exact):
    found = [label for label in labels(node) if label]
    if exact:
        return wanted in found
    return any(wanted.lower() in label.lower() for label in found)


def errors(found):
    shown = [label for node in found for label in labels(node)[:2] if label]
    return [label for label in shown if ERRORS.search(label)]


def find(wanted, timeout, exact=False):
    deadline = time.time() + timeout
    while True:
        found = nodes()
        for node in found:
            if matches(node, wanted, exact) or node.get("class") == wanted:
                return node
        shown = [error for error in errors(found) if wanted.lower() not in error.lower()]
        if shown:
            sys.exit(f"error on screen while looking for {wanted}: {shown[0]}")
        if time.time() > deadline:
            return None
        time.sleep(POLL)


def center(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
    return (left + right) // 2, (top + bottom) // 2


def tap(wanted, timeout, exact):
    node = find(wanted, timeout, exact)
    if node is None:
        sys.exit(f"not found: {wanted}")
    x, y = center(node)
    shell(f"input tap {x} {y}")


def visible():
    seen = []
    for node in nodes():
        for label in (node.get("text"), node.get("content-desc")):
            if label and label not in seen:
                seen.append(label)
    return seen


def type_text(text):
    escaped = text.replace("\\", "\\\\").replace(" ", "%s").replace("'", "\\'")
    shell(f"input text '{escaped}'")


def screenshot(path, scale):
    capture = ["adb", "exec-out", "screencap", "-p"]
    raw = subprocess.run(capture, capture_output=True).stdout
    Path(path).write_bytes(raw)
    if scale == 1:
        return
    from PIL import Image

    image = Image.open(path)
    image.resize((image.width // scale, image.height // scale)).save(path)


def qr():
    with tempfile.NamedTemporaryFile(suffix=".png") as file:
        screenshot(file.name, 1)
        result = subprocess.run(
            ["zbarimg", "-q", "--raw", file.name], capture_output=True, text=True
        )
    if not result.stdout.strip():
        sys.exit("no QR code on screen")
    return result.stdout.strip()


def launch(package, user, tab, data):
    component = f"{package}/.MainActivity"
    if data:
        view = "-a android.intent.action.VIEW"
        shell(f"am start --user {user} {view} -d '{data}' {package}")
        return
    extra = f"--es tab {tab}" if tab else ""
    shell(f"am start --user {user} -n {component} {extra}")


def main():
    parser = argparse.ArgumentParser(
        description="Drive nacre apps on the emulator, across Android users."
    )
    parser.add_argument("-u", "--user", type=int, help="Android user to act as")
    parser.add_argument("-t", "--timeout", type=float, default=10, help="seconds to wait")
    parser.add_argument("-x", "--exact", action="store_true", help="exact label match")
    commands = parser.add_subparsers(dest="command", required=True)

    commands.add_parser("users", help="list users and the current one")
    open_app = commands.add_parser("open", help="start an app or switch it to --tab")
    open_app.add_argument("app", help="app tag, e.g. chat")
    open_app.add_argument("--tab", help="value of the tab extra")
    open_app.add_argument("--data", help="VIEW intent data, e.g. an invite link")
    labelled = {
        "tap": "tap a label, content description or class",
        "wait": "wait until a label is visible",
        "gone": "wait until a label disappears",
        "has": "exit 0 if a label is visible now",
    }
    for name, summary in labelled.items():
        commands.add_parser(name, help=summary).add_argument("label")
    commands.add_parser("type", help="type into the focused field").add_argument("text")
    commands.add_parser("see", help="print visible texts and descriptions")
    shot = commands.add_parser("shot", help="save a screenshot")
    shot.add_argument("path")
    shot.add_argument("--scale", type=int, default=3)
    commands.add_parser("qr", help="decode the QR code on screen")
    commands.add_parser("back", help="press back")
    key = commands.add_parser("key", help="send a keyevent, e.g. ENTER")
    key.add_argument("name")
    commands.add_parser("wake", help="wake and unlock the screen")
    args = parser.parse_args()

    user = args.user if args.user is not None else current_user()
    if args.command not in ("users",):
        switch(user)

    match args.command:
        case "users":
            print(shell("pm list users").strip())
            print(f"current: {current_user()}")
        case "open":
            launch(f"org.nacre.{args.app}", user, args.tab, args.data)
        case "tap":
            tap(args.label, args.timeout, args.exact)
        case "type":
            type_text(args.text)
        case "wait":
            if find(args.label, args.timeout, args.exact) is None:
                sys.exit(f"timed out waiting for: {args.label}")
        case "gone":
            deadline = time.time() + args.timeout
            while find(args.label, 0, args.exact) is not None:
                if time.time() > deadline:
                    sys.exit(f"still visible: {args.label}")
                time.sleep(POLL)
        case "see":
            print("\n".join(visible()))
        case "has":
            sys.exit(0 if find(args.label, 0, args.exact) is not None else 1)
        case "shot":
            screenshot(args.path, args.scale)
        case "qr":
            print(qr())
        case "back":
            shell("input keyevent BACK")
        case "key":
            shell(f"input keyevent KEYCODE_{args.name.upper()}")
        case "wake":
            wake()


if __name__ == "__main__":
    main()
