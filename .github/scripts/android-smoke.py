import contextlib
import json
import re
import socket
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.tcprelay.app"
ACTIVITY = PACKAGE + "/.MainActivity"
LISTEN_PORT = 18443
LAYOUT = "/data/local/tmp/tcp-relay-test.xml"
PAYLOAD = bytes(range(256)) * 8 + b"\x00\xff"


def adb(*args, check=True, data=None, timeout=30):
    result = subprocess.run(
        ["adb", *args], input=data, capture_output=True, text=True, timeout=timeout
    )
    if check and result.returncode:
        raise RuntimeError(f"adb {args}: {result.stderr} {result.stdout}")
    return result.stdout.strip()


def shell(*args, **kwargs):
    return adb("shell", *args, **kwargs)


def wait_for(check, reason, seconds=20):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if result := check():
            return result
        time.sleep(0.25)
    raise AssertionError(reason)


def control(text):
    if "dumped" not in shell("uiautomator", "dump", LAYOUT, check=False):
        return None
    try:
        root = ET.fromstring(adb("exec-out", "cat", LAYOUT, check=False))
    except ET.ParseError:
        return None
    for node in root.iter("node"):
        if text in (node.get("text"), node.get("content-desc")):
            bounds = [int(value) for value in re.findall(r"\d+", node.get("bounds", ""))]
            if len(bounds) == 4 and bounds[0] < bounds[2] and bounds[1] < bounds[3]:
                return (bounds[0] + bounds[2]) // 2, (bounds[1] + bounds[3]) // 2
    return None


def tap(text):
    x, y = wait_for(lambda: control(text), f"Missing control {text!r}", 40)
    shell("input", "tap", str(x), str(y))


def foreground():
    services = shell("dumpsys", "activity", "services", PACKAGE)
    return ".RelayService" in services and "isForeground=true" in services


def round_trip(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=1) as client:
            client.sendall(PAYLOAD)
            received = bytearray()
            while len(received) < len(PAYLOAD):
                part = client.recv(len(PAYLOAD) - len(received))
                if not part:
                    return False
                received.extend(part)
            return bytes(received) == PAYLOAD
    except OSError:
        return False


def echo_connections(listener):
    while True:
        try:
            client, _ = listener.accept()
        except OSError:
            return
        with contextlib.suppress(OSError), client:
            client.settimeout(4)
            while data := client.recv(4096):
                client.sendall(data)


def verify(apk):
    print(adb("install", "-r", apk, timeout=90), flush=True)
    shell("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
    shell("wm", "dismiss-keyguard", check=False)

    with socket.socket() as upstream:
        upstream.bind(("127.0.0.1", 0))
        upstream.listen()
        target = f"tcp:{upstream.getsockname()[1]}"
        adb("reverse", target, target)
        port = int(adb("forward", "tcp:0", f"tcp:{LISTEN_PORT}"))
        threading.Thread(target=echo_connections, args=(upstream,), daemon=True).start()
        try:
            settings = json.dumps({
                "listenIp": "127.0.0.1",
                "listenPort": LISTEN_PORT,
                "targetPort": upstream.getsockname()[1],
                "addresses": "127.0.0.1",
            })
            shell("run-as", PACKAGE, "mkdir", "-p", "files")
            adb("shell", "-T", f"run-as {PACKAGE} sh -c 'cat > files/relay-settings.json'",
                data=settings)
            shell("am", "start", "-W", "-n", ACTIVITY, timeout=60)
            tap("开始监听")
            wait_for(foreground, "Android foreground service did not start")
            wait_for(lambda: round_trip(port), "Initial Android byte forwarding failed")
            service_pid = shell("pidof", PACKAGE + ":relay")
            ui_pid = shell("pidof", PACKAGE)
            assert service_pid.isdigit() and ui_pid.isdigit() and service_pid != ui_pid

            shell("input", "keyevent", "KEYCODE_HOME")
            shell("run-as", PACKAGE, "kill", "-TERM", ui_pid)
            wait_for(lambda: not shell("pidof", PACKAGE, check=False), "UI process stayed alive")
            assert shell("pidof", PACKAGE + ":relay") == service_pid
            assert foreground() and round_trip(port)
            print("Foreground service and byte forwarding survived closing the UI process", flush=True)

            shell("am", "start", "-W", "-n", ACTIVITY, timeout=60)
            tap("停止监听")
            wait_for(lambda: not foreground(), "Android foreground service did not stop")
            wait_for(lambda: not round_trip(port), "Android listener port remained active")
            print("Reopened UI attached to the existing service and stopped it", flush=True)
        finally:
            adb("forward", "--remove", f"tcp:{port}", check=False)
            adb("reverse", "--remove", target, check=False)


if __name__ == "__main__":
    try:
        verify(sys.argv[1])
    except Exception:
        layout = adb("exec-out", "cat", LAYOUT, check=False)
        if layout:
            print(layout[-5000:], file=sys.stderr)
        print(adb("logcat", "-d", "-b", "crash", "-t", "150", check=False), file=sys.stderr)
        logs = adb("logcat", "-d", "-t", "650", check=False)
        print("\n".join(line for line in logs.splitlines()
                        if re.search(r"dev\.tcprelay|foreground|RelayService|AndroidRuntime|tauri",
                                     line, re.I)), file=sys.stderr)
        raise
