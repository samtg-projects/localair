#!/usr/bin/env python3
"""
The closed dev loop Sam asked for on ticket #1019: cast a fixed video to a
running localair receiver from a script, no phone required. Does a real
DIAL launch, reads the screen_id straight off the status XML's
additionalData (see DialHttpServer.kt — skips the pairing-code round trip,
which is only there for real senders that don't expose that), pairs as a
Lounge remote, and sends setPlaylist.

Usage:
    python3 cast_test_harness.py <http-port> [video_id] <host> [--controls] [--watch SECONDS]

<host> is the receiver's LAN address (required: pass it as the third argument, or set LOCALAIR_HOST).

--controls: after setPlaylist, send pause, play, seekTo(60), setVolume(15), next and stopVideo,
a few seconds apart, to exercise the relay to the YouTube app's session.

--watch SECONDS: also subscribe as the remote and print every nowPlaying /
onStateChange the receiver sends back (what a phone's cast bar follows),
for that long. Each line: wall clock, event, state, currentTime/duration.

<http-port> is DialCastService's random port for this run — read it from
`adb logcat -s DialCastService:*` ("DIAL up: ..., http=<port>") after
installing and launching the app; it changes every run.

Then confirm it landed:
    adb -s <device>:5555 logcat -d -s LoungeClient:* DialCastService:*

No multicast involved (SSDP discovery still needs a real phone or a non-WSL
box — see ticket #1019), this only proves the DIAL-launch + Lounge-pairing
+ command path once a sender already has the receiver's address.
"""
import json
import re
import os
import sys
import threading
import time
import uuid
from xml.etree import ElementTree

import requests

API_BASE = "https://www.youtube.com/api/lounge"
DEFAULT_VIDEO_ID = "dQw4w9WgXcQ"


def dial_launch(host: str, http_port: int) -> None:
    pairing_code = str(uuid.uuid4()).upper()
    r = requests.post(
        f"http://{host}:{http_port}/apps/YouTube",
        data={"pairingCode": pairing_code, "theme": "cl", "dialLaunch": "watch"},
    )
    print(f"DIAL launch -> {r.status_code}, Location={r.headers.get('Location')}")


def get_screen_id_from_status(host: str, http_port: int) -> str:
    r = requests.get(f"http://{host}:{http_port}/apps/YouTube")
    ns = {"": "urn:dial-multiscreen-org:schemas:dial"}
    root = ElementTree.fromstring(r.text)
    el = root.find(".//additionalData/screenId", ns)
    if el is None or not el.text:
        raise RuntimeError(f"no screenId in status response: {r.text}")
    return el.text


STATES = {"-1": "unstarted", "0": "ended", "1": "playing", "2": "paused", "3": "buffering"}


def watch_status(params: dict, seconds: float) -> threading.Thread:
    """Reads the remote's own bind stream and prints the screen's status events."""
    def run():
        q = dict(params, RID="rpc", CI="0", TYPE="xmlhttp")
        q.pop("v", None)
        end = time.time() + seconds
        while time.time() < end:
            try:
                with requests.get(f"{API_BASE}/bc/bind", params=q, stream=True,
                                  timeout=(10, 30)) as r:
                    for line in r.iter_lines(decode_unicode=True):
                        if time.time() >= end:
                            return
                        for name, data in re.findall(r'\["(nowPlaying|onStateChange)",(\{[^}]*\})\]', line or ""):
                            d = json.loads(data)
                            print(f"  [{time.strftime('%H:%M:%S')}] {name:<13} "
                                  f"{STATES.get(str(d.get('state')), d.get('state')):<9} "
                                  f"{float(d.get('currentTime') or 0):7.1f}s / "
                                  f"{float(d.get('duration') or 0):7.1f}s"
                                  f"{'  ' + d['videoId'] if d.get('videoId') else ''}", flush=True)
            except requests.RequestException:
                time.sleep(1)
    t = threading.Thread(target=run, daemon=True)
    t.start()
    return t


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)
    controls = "--controls" in sys.argv
    argv = sys.argv[1:]
    watch = 0.0
    if "--watch" in argv:
        i = argv.index("--watch")
        watch = float(argv[i + 1])
        del argv[i:i + 2]
    args = [a for a in argv if a != "--controls"]
    http_port = int(args[0])
    video_id = args[1] if len(args) > 1 else DEFAULT_VIDEO_ID
    host = args[2] if len(args) > 2 else os.environ.get("LOCALAIR_HOST")
    if not host:
        sys.exit("cast_test_harness: give the receiver's address as the 3rd argument or LOCALAIR_HOST")

    # LOCALAIR_SCREEN_ID: skip DIAL and pair straight to that screen (from the receiver's "screen ready: <id>" log
    # line), for a receiver this machine can't reach over the LAN, e.g. an emulator on another host (#1399).
    screen_id = os.environ.get("LOCALAIR_SCREEN_ID")
    if not screen_id:
        dial_launch(host, http_port)
        screen_id = get_screen_id_from_status(host, http_port)
    print(f"screen_id={screen_id}")

    lounge_token = requests.post(
        f"{API_BASE}/pairing/get_lounge_token_batch", data={"screen_ids": screen_id}
    ).json()["screens"][0]["loungeToken"]

    body = {
        "app": "web", "mdx-version": "3", "name": "cast-test-harness", "id": str(uuid.uuid4()),
        "device": "REMOTE_CONTROL", "capabilities": "que,dsdtr,atp,vsp",
        "magnaKey": "cloudPairedDevice", "ui": "false",
        "deviceContext": "user_agent=dunno&window_width_points=&window_height_points=&os_name=android&ms=",
        "theme": "cl", "loungeIdToken": lounge_token,
    }
    r = requests.post(f"{API_BASE}/bc/bind?RID=1&VER=8&CVER=1&auth_failure_option=send_error", data=body)
    print(f"connect -> {r.status_code}")

    # SID/gsession come back inside the chunked body. A real parser (see
    # LoungeClient.kt) walks the length-prefixed chunks properly; a regex
    # is good enough for a one-shot script that only needs these two values.
    sid_match = re.search(r'"c","([^"]+)"', r.text)
    gsession_match = re.search(r'"S","([^"]+)"', r.text)
    if not sid_match or not gsession_match:
        print("failed to parse sid/gsession from:", r.text)
        sys.exit(1)
    sid, gsession = sid_match.group(1), gsession_match.group(1)
    print(f"sid={sid} gsession={gsession}")

    params = {
        "name": "cast-test-harness", "loungeIdToken": lounge_token, "SID": sid, "AID": 0,
        "gsessionid": gsession, "device": "REMOTE_CONTROL", "app": "youtube-desktop",
        "VER": "8", "v": "2", "RID": 2,
    }
    watcher = watch_status(params, watch) if watch else None

    # A remote's first command is ofs 0: YouTube now drops a first command sent at ofs 1 (#1399).
    cmd_body = {"count": 1, "ofs": 0, "req0__sc": "setPlaylist", "req0_videoId": video_id}
    r = requests.post(f"{API_BASE}/bc/bind", data=cmd_body, params=params)
    print(f"setPlaylist({video_id}) -> {r.status_code} {r.text[:100]}")

    if controls:
        steps = [("pause", {}), ("play", {}), ("seekTo", {"newTime": "60"}),
                 ("setVolume", {"volume": "15"}), ("next", {}), ("stopVideo", {})]
        # a cold YouTube TV app takes ~14 s to create its media session on the projector, ~30 s in an emulator (#1399)
        time.sleep(float(os.environ.get("LOCALAIR_CONTROLS_DELAY", "20")))
        for ofs, (command, extra) in enumerate(steps, start=1):
            params["RID"] = ofs + 1
            body = {"count": 1, "ofs": ofs, "req0__sc": command}
            body.update({f"req0_{k}": v for k, v in extra.items()})
            r = requests.post(f"{API_BASE}/bc/bind", data=body, params=params)
            print(f"{command}{extra or ''} -> {r.status_code}")
            time.sleep(float(os.environ.get("LOCALAIR_STEP_GAP", "6")))

    if watcher:
        watcher.join()


if __name__ == "__main__":
    main()
