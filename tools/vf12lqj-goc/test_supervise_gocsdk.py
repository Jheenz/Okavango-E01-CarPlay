#!/usr/bin/env python3

import os
import pathlib
import subprocess
import tempfile
import time


SCRIPT = pathlib.Path(__file__).with_name("supervise_gocsdk.sh")


def wait_for(path: pathlib.Path, content: str, timeout: float = 8.0) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if path.exists() and path.read_text().strip() == content:
            return
        time.sleep(0.05)
    actual = path.read_text().strip() if path.exists() else "<missing>"
    raise AssertionError(f"timed out waiting for {path}={content!r}; actual={actual!r}")


def main() -> None:
    with tempfile.TemporaryDirectory(prefix="vf12lqj-supervisor-") as temporary:
        root = pathlib.Path(temporary)
        work = root / "data/local/tmp/okavango-goc"
        proc = root / "proc"
        socket_dir = root / "dev/socket"
        system_bin = root / "system/bin"
        commands = root / "commands"
        for directory in (work, proc, socket_dir, system_bin, commands):
            directory.mkdir(parents=True, exist_ok=True)

        stock = system_bin / "gocsdk"
        stock.write_text("#!/system/bin/sh\nexit 0\n")
        stock.chmod(0o755)

        candidate = work / "gocsdk"
        candidate.write_text(
            "#!/bin/sh\n"
            "mkdir -p \"$GOC_ROOT/proc/$$\"\n"
            "ln -s \"$GOC_CANDIDATE\" \"$GOC_ROOT/proc/$$/exe\"\n"
            "python3 - \"$GOC_SOCKET\" <<'PY'\n"
            "import os, socket, sys\n"
            "sock = socket.socket(socket.AF_UNIX)\n"
            "sock.bind(sys.argv[1])\n"
            "sock.close()\n"
            "PY\n"
            "trap 'rm -f \"$GOC_ROOT/proc/$$/exe\" \"$GOC_SOCKET\"; "
            "exit 0' HUP INT TERM\n"
            "while true; do sleep 1; done\n"
        )
        candidate.chmod(0o755)

        stop = commands / "stop"
        stop.write_text(
            "#!/bin/sh\nrm -f \"$GOC_ROOT/proc\"/*/exe\nexit 0\n"
        )
        stop.chmod(0o755)
        start = commands / "start"
        start.write_text(
            "#!/bin/sh\nmkdir -p \"$GOC_ROOT/proc/20000\"\n"
            "ln -s \"$GOC_STOCK\" \"$GOC_ROOT/proc/20000/exe\"\nexit 0\n"
        )
        start.chmod(0o755)
        getprop = commands / "getprop"
        getprop.write_text("#!/bin/sh\nprintf 'running\\n'\n")
        getprop.chmod(0o755)

        (proc / "10000").mkdir()
        (proc / "10000/exe").symlink_to(stock)
        (proc / "30000/fd").mkdir(parents=True)
        (proc / "30000/fd/7").symlink_to(root / "dev/pts/1")
        (root / "dev/pts").mkdir(parents=True)

        environment = os.environ.copy()
        environment.update(
            {
                "GOC_ROOT": str(root),
                "GOC_WORK": str(work),
                "GOC_CANDIDATE": str(candidate),
                "GOC_STOCK": str(stock),
                "GOC_PROC_DIR": str(proc),
                "GOC_SOCKET": str(socket_dir / "goc_spp"),
                "GOC_PTY": str(root / "dev/pts/1"),
                "GOC_STOP_CMD": str(stop),
                "GOC_START_CMD": str(start),
                "GOC_GETPROP_CMD": str(getprop),
                "GOC_TEST_SECONDS": "30",
                "GOC_READY_SECONDS": "30",
            }
        )

        subprocess.run(
            ["/bin/sh", "-n", str(SCRIPT)], check=True, cwd=SCRIPT.parent
        )
        state = work / "state"
        for trigger in ("release", "candidate-crash", "timeout"):
            supervisor = subprocess.Popen(
                ["/bin/sh", str(SCRIPT), "run"], env=environment, text=True
            )
            wait_for(state, "READY")
            socket_mode = (socket_dir / "goc_spp").stat().st_mode & 0o777
            if socket_mode != 0o600:
                raise AssertionError(
                    f"{trigger}: goc_spp mode is {socket_mode:o}, expected 600"
                )
            if trigger == "release":
                (work / "restore").touch()
            elif trigger == "candidate-crash":
                candidate_pid = int((work / "candidate.pid").read_text().strip())
                os.kill(candidate_pid, 15)

            expected_result = 1 if trigger == "candidate-crash" else 0
            result = supervisor.wait(timeout=50 if trigger == "timeout" else 20)
            if result != expected_result:
                raise AssertionError(
                    f"{trigger}: supervisor exited with {result}, "
                    f"expected {expected_result}"
                )
            wait_for(state, "RESTORED")
            if not (proc / "20000/exe").is_symlink():
                raise AssertionError(f"{trigger}: stock service was not restarted")
            if (socket_dir / "goc_spp").exists():
                raise AssertionError(f"{trigger}: candidate socket was not removed")
            (work / "restore").unlink(missing_ok=True)

        environment["GOC_TEST_SECONDS"] = "0"
        supervisor = subprocess.Popen(
            ["/bin/sh", str(SCRIPT), "run"], env=environment, text=True
        )
        wait_for(state, "READY")
        (work / "restore").touch()
        result = supervisor.wait(timeout=20)
        if result != 0:
            raise AssertionError(f"persistent: supervisor exited with {result}, expected 0")
        wait_for(state, "RESTORED")
        if (socket_dir / "goc_spp").exists():
            raise AssertionError("persistent: candidate socket was not removed")

    print("supervisor harness: PASS")


if __name__ == "__main__":
    main()
