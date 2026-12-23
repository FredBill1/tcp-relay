import os
from pathlib import Path
import signal
import socket
import subprocess
import sys
import time


HOST = "127.0.0.1"
TIMEOUT = 10


def check_command(command, env, *args, exit_code=0):
    result = subprocess.run(
        [command, *args], env=env, capture_output=True, encoding="utf-8", timeout=TIMEOUT
    )
    assert result.returncode == exit_code, (args, result)
    if exit_code:
        assert result.stderr, (args, result)
    return result.stdout


def connect_when_ready(port, process):
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline and process.poll() is None:
        try:
            return socket.create_connection((HOST, port), timeout=0.25)
        except ConnectionRefusedError:
            time.sleep(0.05)
    raise AssertionError(f"CLI did not listen on {HOST}:{port}")


def read_bytes(connection, length):
    data = bytearray()
    while len(data) < length:
        chunk = connection.recv(length - len(data))
        if not chunk:
            break
        data.extend(chunk)
    return bytes(data)


def enable_console_events():
    if sys.platform != "win32":
        return 0

    import ctypes

    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    pid = ctypes.c_ulong()
    if not kernel32.GetConsoleProcessList(ctypes.byref(pid), 1):
        if not kernel32.AllocConsole():
            raise ctypes.WinError(ctypes.get_last_error())
    return subprocess.CREATE_NEW_PROCESS_GROUP


def assert_closed(connection):
    try:
        assert connection.recv(1) == b""
    except ConnectionResetError:
        pass


def verify_datagrams(upstream, listen_port):
    with socket.socket(type=socket.SOCK_DGRAM) as client:
        client.settimeout(TIMEOUT)
        client.connect((HOST, listen_port))
        upstream_peer = None
        for payload in (b"\x00\xff", bytes(range(256)) * 8, b""):
            client.send(payload)
            received, peer = upstream.recvfrom(65536)
            assert received == payload
            assert upstream_peer is None or peer == upstream_peer
            upstream_peer = peer
            upstream.sendto(payload, peer)
            assert client.recv(65536) == payload


def verify_forwarding(command, env):
    with socket.create_server((HOST, 0)) as upstream, socket.socket(type=socket.SOCK_DGRAM) as udp:
        upstream.settimeout(TIMEOUT)
        udp.settimeout(TIMEOUT)
        target_port = upstream.getsockname()[1]
        udp.bind((HOST, target_port))
        with socket.create_server((HOST, 0)) as reserved:
            listen_port = reserved.getsockname()[1]
            args = (
                "--listen-ip", HOST, "--listen-port", str(listen_port),
                "--target-port", str(target_port), "--address", HOST,
                "--address", f"{HOST}/32", "--retries", "0",
                "--timeout-seconds", "1", "--per-address", "--race",
            )
            check_command(command, env, *args, exit_code=1)

        process = subprocess.Popen(
            [command, *args, "--transport", "both"], env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            encoding="utf-8", creationflags=enable_console_events(),
        )
        try:
            with connect_when_ready(listen_port, process) as client:
                server, _ = upstream.accept()
                with server:
                    client.settimeout(TIMEOUT)
                    server.settimeout(TIMEOUT)
                    payload = bytes(range(256)) * 8
                    client.sendall(payload)
                    assert read_bytes(server, len(payload)) == payload
                    server.sendall(payload[::-1])
                    assert read_bytes(client, len(payload)) == payload[::-1]
                    verify_datagrams(udp, listen_port)

                    stop_signal = signal.CTRL_BREAK_EVENT if sys.platform == "win32" else signal.SIGTERM
                    process.send_signal(stop_signal)
                    assert process.wait(timeout=TIMEOUT) == 0
                    assert_closed(client)
                    assert_closed(server)

            try:
                with socket.create_connection((HOST, listen_port), timeout=TIMEOUT):
                    raise AssertionError("CLI listener remained active after shutdown")
            except ConnectionRefusedError:
                pass
            with socket.socket(type=socket.SOCK_DGRAM) as released:
                released.bind((HOST, listen_port))
        finally:
            if process.poll() is None:
                process.kill()
            stdout, stderr = process.communicate(timeout=TIMEOUT)
            print(stdout, end="")
            if stderr:
                print(stderr, end="", file=sys.stderr)
        assert f"Listening on {HOST}:{listen_port}" in stdout


def main(path):
    command = str(Path(path).resolve())
    env = dict(os.environ)
    for name in ("DISPLAY", "WAYLAND_DISPLAY", "DBUS_SESSION_BUS_ADDRESS"):
        env.pop(name, None)

    help_text = check_command(command, env, "--help")
    assert all(flag in help_text for flag in ("--address", "--timeout-seconds", "--transport"))
    assert check_command(command, env, "--version").startswith("tcp-relay-cli ")
    check_command(command, env, exit_code=2)
    check_command(command, env, "--address", HOST, "--listen-port", "0", exit_code=2)
    check_command(command, env, "--address", HOST, "--transport", "sctp", exit_code=2)
    check_command(command, env, "--address", HOST, "--address", "2001:db8::/129", exit_code=2)
    verify_forwarding(command, env)
    print("Validated CLI flags, bidirectional TCP and UDP forwarding, and signal shutdown")


if __name__ == "__main__":
    main(sys.argv[1])
