"""Exercise the real C ABI and socket lifecycle without contacting Telegram."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import ctypes
import json
from pathlib import Path
import socket
from threading import Event, Thread
import time


def begin_local_check(lib):
    deadline = time.monotonic() + 2
    while time.monotonic() < deadline:
        check_id = lib.BeginConnectionCheck(0)
        if check_id > 0:
            return check_id
        assert check_id == -1, check_id
        time.sleep(0.02)
    raise AssertionError("Proxy bound its socket without reaching the accept loop")


def read_check(lib, check_id):
    deadline = time.monotonic() + 2
    while time.monotonic() < deadline:
        result = lib.ReadConnectionCheck(check_id)
        if result:
            try:
                return json.loads(ctypes.string_at(result))
            finally:
                lib.FreeString(result)
        time.sleep(0.02)
    raise AssertionError("Connection check did not complete")


def stats(lib):
    result = lib.GetStats()
    try:
        return dict(field.split("=", 1) for field in ctypes.string_at(result).decode().split())
    finally:
        lib.FreeString(result)


def drain_logs(lib):
    result = lib.DrainLogs()
    try:
        return ctypes.string_at(result).decode()
    finally:
        lib.FreeString(result)


def check_private_journal(lib, port, secret):
    lib.SetProxyProtocol(1)
    assert lib.StartProxy(b"127.0.0.1", port, b"", secret, 1) == 0
    try:
        drain_logs(lib)
        with socket.create_connection(("127.0.0.1", port), timeout=3) as client:
            client.sendall(b"PROXY TCP4 192.0.2.127 198.51.100.2 40000 1443\r\n")
            client.shutdown(socket.SHUT_WR)
            assert client.recv(1) == b""
        journal = drain_logs(lib)
        assert "client-1" in journal and "PROXY header accepted" in journal, journal
        assert "192.0.2.127" not in journal and "198.51.100.2" not in journal
        assert secret.decode() not in journal
    finally:
        assert lib.StopProxy() == 0
        lib.SetProxyProtocol(0)


def check_network_refresh(lib, port):
    address = ("127.0.0.1", port)
    sampled = Event()
    stop = Event()
    errors = []

    def sample_listener():
        try:
            while not stop.is_set():
                with socket.create_connection(address, timeout=0.25):
                    sampled.set()
                stop.wait(0.01)
        except OSError as error:
            errors.append(error)
            sampled.set()

    with socket.create_connection(address, timeout=1) as old_client:
        sampler = Thread(target=sample_listener)
        sampler.start()
        try:
            assert sampled.wait(timeout=1), "No listener sample before refreshing network"
            deadline = time.monotonic() + 1
            while int(stats(lib)["active"]) == 0 and time.monotonic() < deadline:
                time.sleep(0.01)
            before = stats(lib)
            assert int(before["active"]) > 0, before
            stale_check = begin_local_check(lib)
            assert lib.RefreshProxyNetwork() == 0
            assert old_client.recv(1) == b"", "A stale client survived network refresh"
            assert int(stats(lib)["total"]) >= int(before["total"]), "Refresh reset proxy totals"
            assert read_check(lib, stale_check) == {"local": "changed"}
            assert read_check(lib, begin_local_check(lib))["local"] == "ready"
        finally:
            stop.set()
            sampler.join(timeout=1)
        assert not errors, errors
        assert not sampler.is_alive()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("library", type=Path)
    args = parser.parse_args()
    lib = ctypes.CDLL(str(args.library.resolve()))
    lib.StartProxy.argtypes = [ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_char_p, ctypes.c_int]
    lib.SetCfProxyConfig.argtypes = [ctypes.c_int, ctypes.c_int, ctypes.c_char_p]
    lib.RefreshProxyNetwork.argtypes = []
    lib.RefreshProxyNetwork.restype = ctypes.c_int
    lib.GetStats.restype = ctypes.c_void_p
    lib.DrainLogs.restype = ctypes.c_void_p
    lib.SetProxyProtocol.argtypes = [ctypes.c_int]
    lib.SetProxyProtocol.restype = None
    lib.BeginConnectionCheck.argtypes = [ctypes.c_int]
    lib.BeginConnectionCheck.restype = ctypes.c_int64
    lib.ReadConnectionCheck.argtypes = [ctypes.c_int64]
    lib.ReadConnectionCheck.restype = ctypes.c_void_p
    lib.CancelConnectionCheck.argtypes = [ctypes.c_int64]
    lib.CancelConnectionCheck.restype = None
    lib.FreeString.argtypes = [ctypes.c_void_p]
    lib.SetPoolSize(0)
    lib.SetCfProxyConfig(0, 0, b"")
    secret = b"0123456789abcdef0123456789abcdef"
    assert lib.BeginConnectionCheck(0) == 0
    assert lib.RefreshProxyNetwork() == -1
    assert lib.StartProxy(b"127.0.0.1", 65536, b"", secret, 0) == -2
    assert lib.StartProxy(b"127.0.0.1", 1443, b"", b"invalid", 0) == -2
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        probe.listen()
        port = probe.getsockname()[1]
        assert lib.StartProxy(b"127.0.0.1", port, b"", secret, 0) == -4
        assert lib.BeginConnectionCheck(0) == 0
        assert lib.StartProxy(b"192.0.2.1", port, b"", secret, 0) == -3
    for cycle in range(5):
        assert lib.StartProxy(b"127.0.0.1", port, b"", secret, 0) == 0
        check_id = begin_local_check(lib)
        assert read_check(lib, check_id) == {"local": "ready", "routes": [], "testDc": False}
        cancelled = begin_local_check(lib)
        lib.CancelConnectionCheck(cancelled)
        assert read_check(lib, cancelled) == {"local": "changed"}
        if cycle == 0:
            check_network_refresh(lib, port)
        interrupted = begin_local_check(lib)
        with socket.create_connection(("127.0.0.1", port), timeout=1):
            if cycle == 1:
                with ThreadPoolExecutor(max_workers=1) as executor:
                    refresh = executor.submit(lib.RefreshProxyNetwork)
                    assert lib.StopProxy() == 0
                    assert refresh.result(timeout=2) in (0, -1, -2)
            else:
                assert lib.StopProxy() == 0
        assert read_check(lib, interrupted) == {"local": "changed"}
        assert lib.BeginConnectionCheck(0) == 0
        assert lib.RefreshProxyNetwork() == -1
        with socket.socket() as probe:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            probe.bind(("127.0.0.1", port))
        assert stats(lib)["active"] == "0"
    check_private_journal(lib, port, secret)
    print("Native ABI smoke: occupied port, diagnostics, network refresh, 5 start/stop cycles and private journal passed")


if __name__ == "__main__":
    main()
