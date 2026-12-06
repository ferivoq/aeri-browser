# Copyright 2026 The Aeri Browser Authors
# SPDX-License-Identifier: BSD-3-Clause

"""Wireless-device regression fixtures for browser chrome and page loading."""

from collections import Counter
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler
import re
import subprocess
from urllib.parse import parse_qs, urlsplit


class PhoneFixture(BaseHTTPRequestHandler):
    events = Counter()
    video = b""

    @classmethod
    def prepare(cls):
        cls.events.clear()
        cls.video = subprocess.check_output([
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi",
            "-i", "testsrc2=size=160x90:rate=15", "-t", "2", "-c:v", "libvpx",
            "-an", "-f", "webm", "pipe:1",
        ])

    def do_GET(self):
        request = urlsplit(self.path)
        path = request.path
        content_type = "text/html; charset=utf-8"
        if path in ("/phone-video", "/phone-blocking", "/phone-next"):
            serial = self.events[path] + 1
            self.events[path] = serial
            markup = ('<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">'
                      '<style>body{font:20px system-ui;margin:12px}button,a{display:block;padding:25px}'
                      'video{width:min(75%,320px);display:block}</style>')
            if path == "/phone-video":
                markup += """
                    <title>Aeri phone video fixture</title><h1>Aeri phone video fixture</h1>
                    <button id="enter">Play fullscreen video</button>
                    <video loop muted playsinline preload="auto" src="/phone-video.webm"></video>
                    <script>
                    const video = document.querySelector('video');
                    document.querySelector('#enter').onclick = () => {
                      video.requestFullscreen();
                      video.play();
                    };
                    document.addEventListener('fullscreenchange', () => {
                      fetch(document.fullscreenElement ? '/event/fullscreen-on' : '/event/fullscreen-off');
                    });
                    video.addEventListener('playing', () => fetch('/event/video-playing'), {once:true});
                    </script>"""
            else:
                case = "next" if path == "/phone-next" else "blocking"
                markup += f"""
                    <title>Aeri phone filtering fixture</title><h1>Aeri phone filtering fixture</h1>
                    <a href="/phone-next">Navigate normally</a>
                    <script>
                    let attempt = 0;
                    function check() {{
                      const script = document.createElement('script');
                      script.src = '/adanalytics.js?case={case}&load={serial}&attempt=' + ++attempt;
                      script.onload = () => {{
                        fetch('/event/{case}-allowed?load={serial}');
                        // The first load can race asynchronous filter initialization.
                        if ({serial} === 1 && '{case}' === 'blocking' && attempt < 8)
                          setTimeout(check, 650);
                      }};
                      script.onerror = () => fetch('/event/{case}-blocked?load={serial}');
                      document.head.append(script);
                    }}
                    check();
                    </script>"""
            body = markup.encode()
        elif path == "/phone-video.webm":
            content_type, body = "video/webm", self.video
        elif path == "/adanalytics.js":  # EasyList general script rule.
            content_type, body = "text/javascript", b"/* Local fixture, no advertising. */"
        elif path.startswith("/event/"):
            self.events[(path, parse_qs(request.query).get("load", [""])[0])] += 1
            content_type, body = "text/plain", b"ok"
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_args):
        pass


@contextmanager
def app_language(device, package):
    original = device.run("shell", "cmd", "locale", "get-app-locales", package).decode()
    match = re.search(r"\bare \[([^\]]*)\]", original)
    if not match:
        raise RuntimeError("Couldn't read the current app language")
    tags = ",".join(tag.strip() for tag in match[1].split(","))

    def change(new_tags):
        args = ["--locales", new_tags] if new_tags else []
        result = device.run("shell", "cmd", "locale", "get-app-locales", package).decode()
        current = re.search(r"\bare \[([^\]]*)\]", result)
        if current and ",".join(tag.strip() for tag in current[1].split(",")) == new_tags:
            return
        device.run("shell", "am", "force-stop", package)
        device.run("shell", "cmd", "locale", "set-app-locales", package, *args)

    try:
        yield change
    finally:
        change(tags)
        device.run("shell", "am", "start", "-a", "android.intent.action.MAIN",
                   "-c", "android.intent.category.LAUNCHER", "-p", package)


@contextmanager
def rotate(device):
    mode = device.run("shell", "settings", "get", "system", "accelerometer_rotation").decode().strip()
    rotation = device.run("shell", "settings", "get", "system", "user_rotation").decode().strip()
    if mode not in {"0", "1"} or rotation not in {"0", "1", "2", "3"}:
        raise RuntimeError("Couldn't read the current device rotation preference")

    def lock(value):
        device.run("shell", "cmd", "window", "user-rotation", "lock", value)

    try:
        yield lock
    finally:
        lock(rotation)
        if mode == "1":
            device.run("shell", "cmd", "window", "user-rotation", "free")


def exercise_phone(device, base, package, control, label):
    events = PhoneFixture.events


    def has_chrome(nodes, info="Page info"):
        return control(nodes, info) and control(nodes, "New tab" if info == "Page info" else "Új lap")

    with app_language(device, package) as language, rotate(device) as lock:
        lock("0")
        language("hu")
        device.launch(base + "/phone-video")
        nodes = device.wait("Hungarian Aeri controls display",
                            lambda nodes: has_chrome(nodes, "Az oldal adatai"))
        device.tap(control(nodes, "Lapok megjelenítése"))
        nodes = device.wait("the Hungarian tab overview opens",
                            lambda nodes: control(nodes, "Összes lap bezárása"))
        device.tap(control(nodes, "Beállítások"))
        device.wait("Hungarian Aeri Settings includes the app-language choice",
                    lambda nodes: find_button(nodes, "Az alkalmazás nyelve", label))
        device.capture("phone-hungarian-settings")

        language("en")
        device.launch(base + "/phone-video")

        def external_view(nodes):
            return (events["/phone-video"] > 0 and has_chrome(nodes)
                    and find_button(nodes, "Play fullscreen video", label)
                    and not any(node.get("resource-id", "").endswith(":id/url_bar") for node in nodes))

        device.wait("an external Android VIEW intent opens the page in Aeri",
                    external_view)
        lock("1")
        device.wait("rotation preserves the tab and Aeri controls",
                    lambda nodes: device.rotation == 1 and external_view(nodes))
        device.capture("phone-landscape")
        lock("0")
        nodes = device.wait("the page survives rotation back to portrait",
                            lambda nodes: device.rotation == 0 and external_view(nodes))

        device.tap(find_button(nodes, "Play fullscreen video", label))
        device.wait("playing fullscreen video hides the Aeri bar",
                    lambda nodes: events[("/event/fullscreen-on", "")] > 0
                    and events[("/event/video-playing", "")] > 0
                    and not control(nodes, "New tab") and not control(nodes, "Page info"))
        device.capture("phone-fullscreen")
        device.back()
        device.wait("Android Back exits fullscreen and restores the Aeri bar",
                    lambda nodes: events[("/event/fullscreen-off", "")] > 0 and external_view(nodes))

        exercise_filtering(device, base, control, label)


def find_button(nodes, title, label):
    return next((node for node in nodes if label(node) == title
                 and node.get("enabled") == "true"), None)


def exercise_filtering(device, base, control, label):
    events = PhoneFixture.events

    def open_action(nodes, caption):
        device.tap(control(nodes, "Page info"))
        try:
            nodes = device.wait(f"Page Info offers {caption}", lambda nodes: control(nodes, caption))
        except RuntimeError:
            device.capture("phone-blocking-failure")
            raise
        return control(nodes, caption)

    device.launch(base + "/phone-blocking")
    nodes = device.wait("EasyList blocks the fixture script", lambda nodes:
                        control(nodes, "Page info") and events[("/event/blocking-blocked", "1")])
    device.tap(open_action(nodes, "Reload once without blocking"))
    nodes = device.wait("the one-time reload allows the fixture script", lambda nodes:
                        control(nodes, "Page info") and events[("/event/blocking-allowed", "2")])
    open_action(nodes, "Reload with blocking on")
    device.capture("phone-blocking-paused")
    device.back()
    nodes = device.wait("the troubleshooting page is ready for navigation", lambda nodes:
                        control(nodes, "Page info") and find_button(nodes, "Navigate normally", label))
    device.tap(find_button(nodes, "Navigate normally", label))
    device.wait("the next same-site navigation automatically restores blocking", lambda nodes:
                control(nodes, "Page info") and events[("/event/next-blocked", "1")])
