"""Run only against the isolated emulator created by smoke-gmd.yml."""

import math
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

import grpc


def exercise_power():
    def wakefulness():
        output = subprocess.check_output(
            ["adb", "shell", "dumpsys", "power"], text=True, timeout=8,
        )
        match = re.search(r"\bmWakefulness\s*=\s*(\w+)", output)
        if not match:
            raise RuntimeError("PowerManager did not report wakefulness")
        print(f"PowerManager wakefulness={match[1]}", flush=True)
        return match[1]

    def key(name):
        subprocess.run(["adb", "shell", "input", "keyevent", name], check=True, timeout=10)

    # Wait for the OS transition, independently of the app's broadcast assertions.
    # A fixed delay can expire before the emulator has finished going to sleep.
    try:
        key("KEYCODE_SLEEP")
        deadline = time.monotonic() + 10
        while wakefulness() not in ("Asleep", "Dozing"):
            if time.monotonic() >= deadline:
                raise TimeoutError("Emulator did not enter sleep")
            time.sleep(0.3)
        time.sleep(1)
    finally:
        # A sleeping guest may pause instrumentation, so always wake it from the host.
        for _ in range(3):
            key("KEYCODE_WAKEUP")
            time.sleep(0.5)
            if wakefulness() == "Awake":
                break
        else:
            raise TimeoutError("Emulator did not wake")
        subprocess.run(["adb", "shell", "wm", "dismiss-keyguard"], check=True, timeout=10)


def run_tests(controller, proto):
    namespace = "io.github.opentouchpad"
    api = int(os.environ["PROBE_API"])
    route = sys.argv[2] if sys.argv[1:2] == ["--route"] else None
    observe = sys.argv[2] if sys.argv[1:2] == ["--observe"] else None
    press = "--press" in sys.argv
    single = press or "--single" in sys.argv
    trial = single or "--trial" in sys.argv
    if route:
        tests = (f"InputRouteProbeTest#{route}",)
    elif observe:
        tests = (f"LiveCompatibilityProbeTest#{observe}",)
    elif api < 36:
        tests = ("TwoFingerStreamProbeTest",)
    elif press:
        tests = ("LiveSinglePressE2ETest",)
    elif single:
        tests = ("LiveSingleSwipeE2ETest",)
    elif trial:
        tests = ("LiveTrialE2ETest",)
    else:
        tests = ("TwoFingerStreamProbeTest", "TwoFingerLifecycleE2ETest")
    classes = ",".join(f"{namespace}.e2e.{name}" for name in tests)
    command = [
        "adb", "shell", "am", "instrument", "-w", "-r", "-e", "class", classes,
        "-e", "virtualTouch", "true", f"{namespace}.test/androidx.test.runner.AndroidJUnitRunner",
    ]
    stop = threading.Event()
    move = threading.Event()
    segment_done = threading.Event()
    if not route and not single and observe not in ("pan", "anchor", "swipe", "press", "stationary"):
        move.set()
    errors = []
    samples = []

    def drag(x, y, radius):
        def touch(px, pressure):
            point = proto.Touch(x=px, y=y, identifier=0, pressure=pressure)
            controller.sendTouch(proto.TouchEvent(touches=[point]), timeout=2)

        px = x
        last_progress = time.monotonic()
        moving_since = None
        try:
            while not stop.is_set():
                now = time.monotonic()
                # The raw probe waits for six separate Android callbacks. Each
                # completed segment proves progress, even on a slow emulator.
                # Keep a stall watchdog as well as an overall instrumentation cap.
                if segment_done.is_set():
                    segment_done.clear()
                    last_progress = now
                if now - last_progress > (22 if single or observe or route else 12):
                    errors.append(TimeoutError("Timed out waiting for gesture progress or lift"))
                    break
                # The guest requests motion after the pad latches (swipe)
                # or the target View itself fires onLongClick (press and drag).
                if move.is_set():
                    if moving_since is None:
                        moving_since = now
                    px = x + round(radius * math.sin((now - moving_since) * 5))
                touch(px, 512)
                samples.append(px)
                stop.wait(0.025)
        except grpc.RpcError as exc:
            errors.append(exc)
        finally:
            try:
                touch(px, 0)
            except grpc.RpcError as exc:
                errors.append(exc)

    worker = None
    result = None
    passed = False
    expected_tests = 1 if route or observe or api < 36 else (5 if single and not press else 4)
    # Never let a suspended guest block the job without publishing its partial trace.
    # The route sweep measures many consecutive callbacks in one process.
    cap = "300s" if route else "150s"
    with subprocess.Popen(["timeout", cap, *command], stdout=subprocess.PIPE, text=True) as process:
        try:
            for line in process.stdout:
                print(line, end="", flush=True)
                if line.startswith("INSTRUMENTATION_STATUS: dualProbe="):
                    message = line.strip().split("=", 1)[1]
                    if message.startswith("touch "):
                        worker = threading.Thread(target=drag, args=tuple(map(int, message.split()[1:])))
                        worker.start()
                    elif message == "move":
                        move.set()
                    elif route and message.startswith("route="):
                        segment_done.set()
                    elif not trial and message.startswith("rotationSegment="):
                        segment_done.set()
                    elif message == "lift":
                        stop.set()
                    elif message == "sleep":
                        exercise_power()
                    elif message.startswith("result="):
                        result = message
                if f"OK ({expected_tests} {'test' if expected_tests == 1 else 'tests'})" in line:
                    passed = True
        finally:
            stop.set()
            if worker is not None:
                worker.join()
    if errors:
        raise errors[0]
    if route and result != f"result=measured-{route}":
        raise RuntimeError("Missing input route measurements")
    if press and result != "result=trial-live-press-drag-single-lift":
        raise RuntimeError("Missing long-click and drag confirmation from the target")
    source_ok = len(set(samples)) >= 3
    if observe == "stationary":
        source_ok = len(samples) >= 3 and len(set(samples)) == 1
    if process.returncode or not passed or not result or not source_ok:
        raise RuntimeError("Missing test results or continuous virtual touchscreen input")
    print(f"API {api} virtual touchscreen reports={len(samples)} suite={tests[0]} {result}")


if __name__ == "__main__":
    # Use the controller definitions shipped with the running emulator.
    lib = Path(os.environ["ANDROID_HOME"]) / "emulator" / "lib"
    with tempfile.TemporaryDirectory() as generated:
        subprocess.run([
            sys.executable, "-m", "grpc_tools.protoc", f"-I{lib}",
            f"--python_out={generated}", f"--grpc_python_out={generated}",
            str(lib / "emulator_controller.proto"),
        ], check=True)
        sys.path.insert(0, generated)
        import emulator_controller_pb2 as proto
        from emulator_controller_pb2_grpc import EmulatorControllerStub

        with grpc.insecure_channel("127.0.0.1:8554") as channel:
            grpc.channel_ready_future(channel).result(timeout=10)
            run_tests(EmulatorControllerStub(channel), proto)
