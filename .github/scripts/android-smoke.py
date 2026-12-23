import contextlib
import os
from pathlib import Path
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
UDP_CHECK = "/data/local/tmp/tcp-relay-udp-check"


def adb(*args, check=True, timeout=30):
    result = subprocess.run(
        ["adb", *args], capture_output=True, text=True, timeout=timeout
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


def control(labels, editable):
    if "dumped" not in shell("uiautomator", "dump", LAYOUT, check=False):
        return None
    try:
        root = ET.fromstring(adb("exec-out", "cat", LAYOUT, check=False))
    except ET.ParseError:
        return None
    for node in root.iter("node"):
        if editable and node.get("class") != "android.widget.EditText":
            continue
        resource_id = node.get("resource-id", "").rsplit("/", 1)[-1]
        if any(label in (node.get("text"), node.get("content-desc"), resource_id) for label in labels):
            bounds = [int(value) for value in re.findall(r"\d+", node.get("bounds", ""))]
            if len(bounds) == 4 and bounds[0] < bounds[2] and bounds[1] < bounds[3]:
                return (bounds[0] + bounds[2]) // 2, (bounds[1] + bounds[3]) // 2
    return None


def tap(*labels, editable=False):
    x, y = wait_for(lambda: control(labels, editable), f"Missing control {labels!r}", 40)
    shell("input", "tap", str(x), str(y))


def enter_value(value, *labels, initial=""):
    tap(*labels, editable=True)
    if initial:
        shell("input", "keyevent", "KEYCODE_MOVE_END", *(["KEYCODE_DEL"] * len(initial)))
    shell("input", "text", value)


def enter_settings(target_port):
    tap("transport", "TCP")
    tap("TCP + UDP")
    enter_value(str(target_port), "target-port", "443", initial="443")
    enter_value("127.0.0.1", "addresses", "IPv4、IPv6 或 CIDR，每行一条")
    if "mInputShown=true" in shell("dumpsys", "input_method"):
        shell("input", "keyevent", "KEYCODE_BACK")


def close_background_ui():
    shell("am", "kill", "--user", "current", PACKAGE)
    return not shell("pidof", PACKAGE, check=False)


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


def install_datagram_check():
    compiler = Path(os.environ["NDK_HOME"]) / "toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android29-clang"
    source = Path(__file__).with_name("android-udp-check.c")
    executable = Path(os.environ["RUNNER_TEMP"]) / "tcp-relay-udp-check"
    subprocess.run([compiler, "-O2", "-Wall", "-Wextra", "-Werror", source, "-o", executable],
                   check=True)
    adb("push", str(executable), UDP_CHECK)
    shell("chmod", "755", UDP_CHECK)


def datagram_round_trip(target_port):
    output = shell(UDP_CHECK, str(LISTEN_PORT), str(target_port), check=False, timeout=5)
    return output == "UDP round trip succeeded"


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
    package_info = shell("dumpsys", "package", PACKAGE)
    for line in package_info.splitlines():
        if line.strip().startswith(("versionCode=", "versionName=")):
            print(line.strip(), flush=True)
    shell("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
    shell("wm", "dismiss-keyguard", check=False)
    install_datagram_check()

    with socket.create_server(("127.0.0.1", 0)) as upstream:
        target_port = upstream.getsockname()[1]
        target = f"tcp:{target_port}"
        adb("reverse", target, target)
        port = int(adb("forward", "tcp:0", f"tcp:{LISTEN_PORT}"))
        try:
            threading.Thread(target=echo_connections, args=(upstream,), daemon=True).start()
            shell("am", "start", "-W", "-n", ACTIVITY, timeout=60)
            enter_settings(target_port)
            tap("开始监听")
            wait_for(foreground, "Android foreground service did not start")
            wait_for(lambda: round_trip(port), "Initial Android byte forwarding failed")
            wait_for(lambda: datagram_round_trip(target_port), "Initial Android datagram forwarding failed")
            service_pid = shell("pidof", PACKAGE + ":relay")
            ui_pid = shell("pidof", PACKAGE)
            assert service_pid.isdigit() and ui_pid.isdigit() and service_pid != ui_pid

            shell("input", "keyevent", "KEYCODE_HOME")
            wait_for(close_background_ui, "UI process stayed alive")
            assert shell("pidof", PACKAGE + ":relay") == service_pid
            assert foreground() and round_trip(port)
            assert datagram_round_trip(target_port)
            print("Foreground service and TCP and UDP forwarding survived closing the UI process", flush=True)

            shell("am", "start", "-W", "-n", ACTIVITY, timeout=60)
            tap("停止监听")
            wait_for(lambda: not foreground(), "Android foreground service did not stop")
            wait_for(lambda: not round_trip(port), "Android listener port remained active")
            assert not datagram_round_trip(target_port)
            print("Reopened UI attached to the existing service and stopped it", flush=True)
        finally:
            adb("forward", "--remove", f"tcp:{port}", check=False)
            adb("reverse", "--remove", target, check=False)
            shell("rm", "-f", UDP_CHECK, check=False)


if __name__ == "__main__":
    try:
        verify(sys.argv[1])
    except Exception:
        layout = adb("exec-out", "cat", LAYOUT, check=False)
        if layout:
            print(layout[:10000], file=sys.stderr)
        print(adb("logcat", "-d", "-b", "crash", "-t", "150", check=False), file=sys.stderr)
        logs = adb("logcat", "-d", "-t", "650", check=False)
        print("\n".join(line for line in logs.splitlines()
                        if re.search(r"dev\.tcprelay|foreground|RelayService|AndroidRuntime|tauri",
                                     line, re.I)), file=sys.stderr)
        raise
