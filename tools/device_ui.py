"""Thin Python UI driver for the test phones, built on uiautomator2.

WHY THIS EXISTS
    Raw `adb shell uiautomator dump` on the API 29 Redmi Note 7 Pro (MIUI)
    always fails after ~10 s with "ERROR: could not get idle state.": the ROM
    never reports an idle accessibility stream (AOSP's dump CLI calls
    UiAutomation.waitForIdle() first and has no flag to skip it). Screenshots +
    coordinate taps work there (scale rendered->real ~ 1.17), but every step
    needs a vision round-trip.

    uiautomator2 talks to its own on-device agent and exposes the configurator;
    setting waitForIdleTimeout to 0 skips the idle wait, so dump_hierarchy()
    returns the real accessibility tree (text, content-desc, bounds) instantly.
    Verified on API 29 bbf8ca69 and usable on the HyperOS API 35 device (its
    agent APK may have to be installed manually there: adb install is
    USER_RESTRICTED, so push the agent APK to /sdcard/Download and install from
    Files first).

SETUP (this machine: Python 3.14.6)
    pip install -U uiautomator2
    (the agent APK is installed automatically on the first connect; adb needed)

USAGE
    python tools/device_ui.py [serial] info
    python tools/device_ui.py [serial] texts
    python tools/device_ui.py [serial] dump [out.xml]
    python tools/device_ui.py [serial] tap-text "Allow once" [--timeout 5]
    python tools/device_ui.py [serial] tap-desc "Stop" [--timeout 5]
    python tools/device_ui.py [serial] wait-text "New chat" [--timeout 10]
    python tools/device_ui.py [serial] screenshot out.png
    python tools/device_ui.py [serial] size

`screenshot` is also the evidence path: it writes the PNG the harness archives.
"""

import argparse
import sys
import time
import xml.etree.ElementTree as ET

import uiautomator2 as u2

DEFAULT_SERIAL = "bbf8ca69"


def connect(serial: str):
    d = u2.connect(serial)
    # The MIUI fix: never wait for the ROM's accessibility stream to go idle.
    # Applied to every command; without it uiautomator2 can stall the same way
    # the stock CLI does.
    d.jsonrpc.setConfigurator({"waitForIdleTimeout": 0, "waitForSelectorTimeout": 0})
    return d


def visible_texts(d):
    xml = d.dump_hierarchy()
    out = []
    for node in ET.fromstring(xml).iter("node"):
        for attr in ("text", "content-desc"):
            value = (node.get(attr) or "").strip()
            if value and value not in out:
                out.append(value)
    return out


def wait_for(d, by: str, value: str, timeout: float):
    """Polls dump_hierarchy so the wait is independent of idle state."""
    deadline = time.time() + timeout
    while True:
        xml = d.dump_hierarchy()
        if value in xml:
            # Also make sure an actual node carries the text/desc.
            for node in ET.fromstring(xml).iter("node"):
                if value in ((node.get("text") or ""), (node.get("content-desc") or "")):
                    return node
        if time.time() > deadline:
            return None
        time.sleep(0.25)


def node_center(node):
    bounds = node.get("bounds", "")
    # bounds="[x1,y1][x2,y2]"
    try:
        left, right = bounds.split("][")
        x1, y1 = (int(v) for v in left.lstrip("[").split(","))
        x2, y2 = (int(v) for v in right.rstrip("]").split(","))
    except Exception:
        return None
    return (x1 + x2) // 2, (y1 + y2) // 2


def cmd_info(d, _args):
    info = d.info
    print({k: info.get(k) for k in
           ("currentPackageName", "displayWidth", "displayHeight", "sdkInt",
            "productName", "screenOn")})
    return 0


def cmd_size(d, _args):
    print(d.window_size())
    return 0


def cmd_texts(d, _args):
    values = visible_texts(d)
    print(" | ".join(values) if values else "(no text/desc nodes)")
    return 0


def cmd_dump(d, args):
    xml = d.dump_hierarchy()
    if args.out:
        with open(args.out, "w", encoding="utf-8") as fh:
            fh.write(xml)
        print(f"wrote {args.out} ({len(xml)} bytes)")
    else:
        print(xml)
    return 0


def _tap(d, by: str, value: str, timeout: float) -> int:
    node = wait_for(d, by, value, timeout)
    if node is None:
        print(f"NOT-FOUND: {by}={value!r} after {timeout}s; visible: "
              + " | ".join(visible_texts(d)))
        return 3
    center = node_center(node)
    if center is None:
        print(f"NO-BOUNDS for {value!r}")
        return 4
    x, y = center
    d.click(x, y)
    print(f"tapped {value!r} at ({x},{y})")
    return 0


def cmd_tap_text(d, args):
    return _tap(d, "text", args.value, args.timeout)


def cmd_tap_desc(d, args):
    return _tap(d, "desc", args.value, args.timeout)


def cmd_wait_text(d, args):
    node = wait_for(d, "text", args.value, args.timeout)
    if node is None:
        print(f"TIMEOUT waiting for {args.value!r}")
        return 3
    print(f"found {args.value!r} at {node.get('bounds')}")
    return 0


def cmd_screenshot(d, args):
    d.screenshot(args.path)
    print(f"wrote {args.path}")
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("serial", nargs="?", default=DEFAULT_SERIAL)
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("info")
    sub.add_parser("size")
    sub.add_parser("texts")
    p = sub.add_parser("dump"); p.add_argument("out", nargs="?")
    p = sub.add_parser("tap-text"); p.add_argument("value"); p.add_argument("--timeout", type=float, default=5.0)
    p = sub.add_parser("tap-desc"); p.add_argument("value"); p.add_argument("--timeout", type=float, default=5.0)
    p = sub.add_parser("wait-text"); p.add_argument("value"); p.add_argument("--timeout", type=float, default=10.0)
    p = sub.add_parser("screenshot"); p.add_argument("path")
    args = parser.parse_args(argv)

    handlers = {
        "info": cmd_info, "size": cmd_size, "texts": cmd_texts, "dump": cmd_dump,
        "tap-text": cmd_tap_text, "tap-desc": cmd_tap_desc,
        "wait-text": cmd_wait_text, "screenshot": cmd_screenshot,
    }
    try:
        d = connect(args.serial)
    except Exception as exc:  # noqa: BLE001 - CLI boundary
        print(f"connect failed for {args.serial}: {exc}", file=sys.stderr)
        return 2
    return handlers[args.cmd](d, args)


if __name__ == "__main__":
    sys.exit(main())
