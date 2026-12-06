# Copyright 2026 The Aeri Browser Authors
# SPDX-License-Identifier: BSD-3-Clause

"""Local image fixture and frame checks for Aeri's Android bottom bars."""

from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler
import json
import os
from pathlib import Path
import re
from statistics import median
import struct
import subprocess
import time
import zlib

ROOT = Path(__file__).resolve().parents[1]
SDK = ROOT / ".aeri/upstream/src/third_party/android_sdk/public"
JDK = ROOT / ".aeri/upstream/src/third_party/jdk/current"
PACKAGE = "org.aeribrowser.dev"


def make_image():
    def chunk(kind, data):
        return (struct.pack(">I", len(data)) + kind + data
                + struct.pack(">I", zlib.crc32(kind + data)))

    width, height = 440, 216
    rows = (b"\0" + bytes((31, 81, 112)) * width) * height
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


class MotionFixture(BaseHTTPRequestHandler):
    image = make_image()
    requests = 0

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path == "/motion":
            mime = "text/html; charset=utf-8"
            body = b"""<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
                <title>Aeri motion fixture</title><style>
                html{background:#e3f2fa;color:#102c45;color-scheme:only light}
                body{font:17px/1.5 system-ui;margin:22px}img{width:100%;height:150px;border-radius:10px}
                article{min-height:180vh}h1{margin:12px 0}</style>
                <article><h1>Aeri motion fixture</h1><img src="/motion.png" alt="Test illustration">
                <p>This local page exercises image sheets and bottom-bar transitions.</p></article>"""
        elif path == "/motion.png":
            type(self).requests += 1
            mime, body = "image/png", self.image
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass


def find(nodes, name, clickable=False):
    return next((node for node in nodes
                 if (node.get("content-desc") or node.get("text")) == name
                 and (not clickable or node.get("clickable") == "true")), None)


def center(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node["bounds"]))
    return (left + right) // 2, (top + bottom) // 2


def style(nodes):
    return "Floating" if any(n.get("content-desc", "").startswith("Edit address for ") for n in nodes) else "Classic"


def showing_browser(nodes):
    return find(nodes, "Show tabs", True) and find(nodes, "Page info", True)


def choose_style(device, target):
    nodes = device.wait("browser controls visible", showing_browser)
    if style(nodes) == target:
        return nodes
    device.tap(find(nodes, "Show tabs", True))
    tabs = device.wait("Tabs opens", lambda n: find(n, "Close all tabs", True))
    device.tap(find(tabs, "Settings", True))
    settings = device.wait("Aeri Settings opens", lambda n: find(n, "Bottom bar"))
    device.tap(find(settings, "Bottom bar"))
    options = device.wait("bottom bar choices open", lambda n: find(n, target))
    device.tap(find(options, target))
    device.wait(f"{target} selected", lambda n: (find(n, target) or {}).get("checked") == "true")
    device.back()
    device.wait("Aeri Settings returns", lambda n: find(n, "Appearance"))
    device.back()
    device.wait("Tabs returns", lambda n: find(n, "Close all tabs", True))
    device.back()
    return device.wait(f"{target} browser bar visible", lambda n: showing_browser(n) and style(n) == target)


@contextmanager
def recording(device, clip, width, height):
    remote = f"/data/local/tmp/aeri-motion-{os.getpid()}-{clip.stem}.mp4"
    process = subprocess.Popen(
        [device.adb, *device.transport, "shell", "screenrecord", "--size", f"{width}x{height}",
         "--bit-rate", "8000000", "--time-limit", "12", remote],
        stdout=subprocess.DEVNULL,
    )
    try:
        time.sleep(0.75)
        yield
        if process.wait(timeout=15) != 0:
            raise RuntimeError("Android screenrecord failed")
        device.run("pull", remote, str(clip))
    finally:
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=5)
        device.run("shell", "rm", "-f", remote, check=False)


def verify_frames(clip, width, height, x, base_y, classic):
    metadata = subprocess.check_output([
        "ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
        "frame=best_effort_timestamp_time", "-of", "json", str(clip),
    ])
    times = [float(frame["best_effort_timestamp_time"]) for frame in json.loads(metadata)["frames"]]
    # Scan the plus glyph and enough of the pill's upper edge to identify a cached copy.
    crop_width = 240 if classic else 48
    left = max(0, min(width - crop_width, x - crop_width // 2)) // 2 * 2
    top = (base_y - 40) // 2 * 2
    rows = height - top
    values = subprocess.check_output([
        "ffmpeg", "-v", "fatal", "-i", str(clip), "-map", "0:v:0", "-vf",
        f"crop={crop_width}:{rows}:{left}:{top},format=gray",
        "-fps_mode", "passthrough", "-f", "rawvideo", "-",
    ])
    stride = crop_width * rows
    if len(values) != stride * len(times):
        raise RuntimeError("Capture timestamps do not match video frames")
    cx = x - left
    positions = []
    contrasts = []
    for index, stamp in enumerate(times):
        frame = values[index * stride:(index + 1) * stride]
        candidates = []
        def pixel(px, py):
            return frame[py * crop_width + px]

        for y in range(base_y - top - 5, rows - 12):
            for px in range(cx - 2, cx + 3):
                for arm in (5, 7, 9):
                    light = min(pixel(px, y), pixel(px - arm, y), pixel(px + arm, y),
                                pixel(px, y - arm), pixel(px, y + arm))
                    dark = max(pixel(px - arm, y - arm), pixel(px + arm, y - arm),
                               pixel(px - arm, y + arm), pixel(px + arm, y + arm))
                    if light - dark >= 34:
                        candidates.append((light - dark, y + top))
        if not candidates:
            positions.append((stamp, None))
        else:
            _, position = max(candidates)
            positions.append((stamp, position))
            if any(abs(y - base_y) <= 5 for _, y in candidates) and any(y >= base_y + 12 for _, y in candidates):
                raise RuntimeError(f"{clip.name} contains two plus glyphs at {stamp:.3f}s")
        if classic:
            edge = base_y - top - 21
            contrasts.append(median(frame[edge * crop_width + cx + 16:edge * crop_width + cx + 34])
                             - median(frame[edge * crop_width:edge * crop_width + 16]))

    upward = []
    for i, (stamp, y) in enumerate(positions):
        if y is None or abs(y - base_y) > 6:
            continue
        approach = [(j, py) for j, (t, py) in enumerate(positions[max(0, i - 16):i], max(0, i - 16))
                    if 0 < stamp - t < 0.35 and py is not None and py > base_y + 6]
        if len({py for _, py in approach}) >= 3 and approach[0][1] > approach[-1][1]:
            upward.append(approach)
    if not upward:
        raise RuntimeError(f"{clip.name} has no measurable upward bar slide")
    if classic:
        visible = median(contrasts[-5:])
        early = [contrasts[j] for j, py in upward[-1] if py >= base_y + 25]
        if visible < 18 or not early:
            raise RuntimeError(f"{clip.name} does not expose enough of the resting slot for comparison")
        if any(delta > visible * 0.60 for delta in early):
            raise RuntimeError(f"{clip.name} retains a cached pill behind the sliding bar")
    print(f"PASS {clip.stem} returns with a single sliding bar", flush=True)


def cancel_gesture(device, output, height, width):
    source = ROOT / "tools/AeriBackGesture.java"
    platform = SDK / "platforms" / "android-37.2" / "android.jar"
    d8 = SDK / "build-tools" / "37.0.0" / "d8"
    classes = output / "gesture-classes"
    classes.mkdir(exist_ok=True)
    archive = output / "gesture.jar"
    subprocess.run([str(JDK / "bin/javac"), "--release", "17", "-cp", str(platform),
                    "-d", str(classes), str(source)], check=True)
    subprocess.run([str(d8), "--min-api", "29", "--lib", str(platform), "--output", str(archive),
                    str(classes / "AeriBackGesture.class")],
                   check=True, env=dict(os.environ, JAVA_HOME=str(JDK)))
    remote = f"/data/local/tmp/aeri-gesture-{os.getpid()}.jar"
    device.run("push", str(archive), remote)
    try:
        device.run("shell", f"CLASSPATH={remote}", "app_process", "/system/bin",
                   "AeriBackGesture", str(height // 2), str(width // 5))
    finally:
        device.run("shell", "rm", "-f", remote, check=False)


def exercise_motion(device, base, output):
    output.mkdir(parents=True, exist_ok=True)
    screen_size = device.run("shell", "wm", "size").decode()
    width, height = map(int, re.findall(r"(\d+)x(\d+)", screen_size)[-1])
    clip_width = min(width, 720) // 2 * 2
    clip_height = round(height * clip_width / width / 2) * 2
    gesture_nav = device.run("shell", "settings", "get", "secure", "navigation_mode").strip() == b"2"
    device.run("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN", "-c",
               "android.intent.category.LAUNCHER", "-p", PACKAGE)
    current = device.wait("Aeri is open", lambda n: find(n, "New tab", True))
    device.open_search(current, "New tab")
    device.submit(base + "/motion")
    nodes = device.wait("local image loaded", lambda n: MotionFixture.requests and showing_browser(n))
    original = style(nodes)
    try:
        for target in ("Classic", "Floating"):
            nodes = choose_style(device, target)
            new_tab = find(nodes, "New tab", True)
            x, y = center(new_tab)
            image = find(nodes, "Test illustration")
            ix, iy = center(image) if image else (width // 2, int(height * 0.22))
            clip = output / f"{target.lower()}-image-preview.mp4"
            with recording(device, clip, clip_width, clip_height):
                device.run("shell", "input", "swipe", str(ix), str(iy), str(ix), str(iy), "650")
                menu = device.wait("image menu opens", lambda n: find(n, "Preview image"))
                before = MotionFixture.requests
                device.tap(find(menu, "Preview image"))
                device.wait("image preview loads", lambda n: MotionFixture.requests > before and find(n, "Close", True))
                time.sleep(0.4)
                device.back()
                nodes = device.wait("Back reveals the browser", showing_browser)
                time.sleep(0.45)
            verify_frames(clip, clip_width, clip_height, round(x * clip_width / width),
                          round(y * clip_height / height), target == "Classic")

            info = device.open_page_info(nodes)
            clip = output / f"{target.lower()}-summary-back.mp4"
            with recording(device, clip, clip_width, clip_height):
                device.tap(find(info, "Summarize", True))
                device.wait("Page Summary opens", lambda n: find(n, "Page summary"))
                device.back()
                nodes = device.wait("Back from Page Summary reveals the browser", showing_browser)
                time.sleep(0.45)
            verify_frames(clip, clip_width, clip_height, round(x * clip_width / width),
                          round(y * clip_height / height), target == "Classic")

        if gesture_nav:
            device.open_page_info(nodes)
            cancel_gesture(device, output, height, width)
            device.wait("canceled edge Back leaves Page info open", lambda n: find(n, "Copy link", True))
            device.back()
            nodes = device.wait("Back closes Page info", showing_browser)
        else:
            print("Predictive Back cancellation needs gesture navigation on the test device.", flush=True)

        device.open_search(nodes, "New tab")
        device.back()
        device.wait("hiding the keyboard leaves Search open", lambda n:
                    any(node.get("resource-id", "").endswith(":id/aeri_search_input") for node in n)
                    and not device.keyboard_visible())
        device.back()
        device.wait("Back closes Search", showing_browser)
    finally:
        choose_style(device, original)
