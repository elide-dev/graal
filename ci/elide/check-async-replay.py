"""Real loopback DAP client for the failing async fixture. Run via check-async-replay.sh."""
from collections import deque
import hashlib
import json
import math
import os
from pathlib import Path
import re
import socket
import statistics
import subprocess
import sys
import threading
import time


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def fingerprint(classpath, classes, bci):
    # Match the exact artifact contents across launches, independent of repository locations.
    digest = hashlib.sha256(bci.encode())
    for item in [classes, *map(Path, classpath.split(os.pathsep))]:
        files = sorted(item.rglob("*.class")) if item.is_dir() else [item]
        for file in files:
            h = hashlib.sha256()
            with file.open("rb") as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    h.update(block)
            digest.update(h.digest())
    return digest.hexdigest()


class DAP:
    def __init__(self, sock, reader):
        self.sock = sock
        self.reader = reader
        self.seq = 0
        self.events = deque()
        self.thread = None

    def receive(self):
        header = self.reader.readline()
        check(header.startswith(b"Content-Length:"), header)
        size = int(header.split(b":")[1])
        check(self.reader.readline() == b"\r\n", header)
        return json.loads(self.reader.read(size))

    def request(self, command, *, success=True, **arguments):
        self.seq += 1
        packet = json.dumps(dict(type="request", seq=self.seq, command=command, arguments=arguments)).encode()
        self.sock.sendall(b"Content-Length: %d\r\n\r\n" % len(packet) + packet)
        while True:
            message = self.receive()
            if message["type"] == "event":
                self.events.append(message)
                continue
            check(message["request_seq"] == self.seq and message["success"] == success, message)
            return message.get("body", {})

    def stopped(self):
        while True:
            event = self.events.popleft() if self.events else self.receive()
            if event.get("event") == "stopped":
                self.thread = event["body"]["threadId"]
                return event["body"]["reason"]

    def frame(self):
        return self.request("stackTrace", threadId=self.thread)["stackFrames"][0]

    def aliases(self, frame, expected):
        refs = []
        for name in ("state", "alias"):
            result = self.request("evaluate", frameId=frame["id"], expression=name)
            ref = result["variablesReference"]
            check(ref > 0, result)
            fields = self.request("variables", variablesReference=ref)["variables"]
            values = [v["value"] for v in fields if v["name"] == "value"]
            check(values == [str(expected)], (frame["line"], name, values, expected))
            refs.append(ref)
        check(refs[0] == refs[1], ("aliases lost identity", refs))


def transcript(dap, proc, language, bci):
    name = "failure.js" if language == "js" else "failure.py"
    caps = dap.request("initialize", adapterID="graal", linesStartAt1=True, columnsStartAt1=True)
    check(caps["supportsStepBack"] and not caps["supportsSetVariable"], caps)
    dap.request("attach")
    dap.request("configurationDone")
    proc.stdin.write(b"x")
    proc.stdin.flush()
    dap.stopped()
    check(dap.frame()["source"]["name"] == name, "Unexpected entry source")
    lines = [7, 9, 11, 13, 14]
    points = dap.request("setBreakpoints", source=dict(path="/fixture/" + name),
                         breakpoints=[dict(line=line) for line in lines])["breakpoints"]
    check([point["line"] for point in points if point["verified"]] == lines, points)
    seeks = []
    expected_stops = []
    cycles = int(os.environ.get("REPLAY_CYCLES", "2"))
    check(2 <= cycles <= 20, "Expected 2 to 20 reverse cycles")

    def visit(action, line, value, cursor, expected_reason="breakpoint"):
        expected_stops.append((line, cursor))
        before = time.perf_counter_ns()
        dap.request(action, threadId=dap.thread)
        reason = dap.stopped()
        elapsed = (time.perf_counter_ns() - before) / 1e6
        if action in ("stepBack", "reverseContinue"):
            seeks.append(elapsed)
        frame = dap.frame()
        check(reason == expected_reason and frame["source"]["name"] == name and frame["line"] == line,
              (action, reason, frame, line, expected_reason))
        dap.aliases(frame, value)
        print(f"{language} {action} {reason} {name}:{line} state=alias={value} event={cursor}", flush=True)
        return frame

    # The seed consumes one event, each submission two and each completion three.
    # The first delivered completion advances the cursor to 8. The second takes it to 11.
    frame = visit("continue", 7, 10, 8)
    # The function is declared in the language's top scope, outside the local variables.
    function = dap.request("evaluate", expression="run", frameId=frame["id"])
    check("run" in function["result"], function)
    dap.request("evaluate", expression="run()", frameId=frame["id"], success=False)
    dap.request("evaluate", expression="state.value = 999", frameId=frame["id"], success=False)
    for attempt in range(cycles + 1):
        visit("next", 8, 30, 8, "step")
        # AST stepping exposes the resumed await. Bytecode stepping advances to line 9.
        if language == "js" and bci == "false":
            visit("next", 8, 30, 11, "step")
        visit("next", 9, 30, 11)
        if attempt < cycles:
            # Suspend and resume share line 8. The journal position distinguishes the visits.
            visit("stepBack", 8, 30, 11, "step")
            visit("stepBack", 8, 30, 8, "step")
            visit("stepBack", 7, 10, 8)

    for value in (42, 43, 44):
        visit("continue", 11, value, 11)
    visit("continue", 13, 45, 11)
    for attempt in range(2):
        visit("continue", 14, 45, 13)
        dap.request("setExceptionBreakpoints", filters=["all"])
        visit("continue", 14, 45, 13, "exception")
        error = dap.request("exceptionInfo", threadId=dap.thread)
        check(error["exceptionId"] == ("Error" if language == "js" else "RuntimeError") and
              "fixture failure 45" in error["description"], error)
        dap.request("setExceptionBreakpoints", filters=[])
        if attempt == 0:
            visit("reverseContinue", 13, 45, 11)
    dap.request("continue", threadId=dap.thread)
    output = []
    while True:
        line = proc.stdout.readline().decode().strip()
        check(line, ("debugger closed before completion", output))
        output.append(line)
        if line.startswith("REPLAYED "):
            break
    check(line == "REPLAYED 45 host=[]", line)
    observed = [tuple(map(int, line.split()[1:])) for line in output if line.startswith("STOP ")]
    check([stop for stop in observed if stop[0] >= 7] == expected_stops, observed)
    restarts = [int(line.split()[1]) / 1e6 for line in output if line.startswith("SEEK ")]
    check(len(restarts) == len(seeks), (restarts, seeks))
    dap.request("disconnect")
    proc.stdin.write(b"y")
    proc.stdin.flush()
    check(proc.wait(timeout=30) == 0, proc.returncode)
    for label, samples in (("command-to-stop", seeks), ("prepareSeek-to-stop", restarts)):
        print(f"{language} DAP {label} seeks={len(samples)} p50-ms={statistics.median(samples):.3f} "
              f"p95-ms={sorted(samples)[math.ceil(0.95 * len(samples)) - 1]:.3f}", flush=True)


def debug(command, language, bci):
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        watchdog = threading.Timer(180, proc.kill)
        watchdog.start()
        try:
            line = proc.stdout.readline()
            endpoint = re.search(rb"listening on /127\.0\.0\.1:(\d+)", line)
            check(endpoint, line)
            with socket.create_connection(("127.0.0.1", int(endpoint[1])), timeout=45) as sock:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                with sock.makefile("rb") as reader:
                    transcript(DAP(sock, reader), proc, language, bci)
        finally:
            watchdog.cancel()
            if proc.poll() is None:
                proc.kill()


def main():
    classes = Path(sys.argv[1])
    classpath = os.environ["CLASSPATH"]
    bci = os.environ.get("REPLAY_JS_BCI", "false")
    check(bci in ("true", "false"), "REPLAY_JS_BCI must be true or false")
    build = fingerprint(classpath, classes, bci)
    print(f"Async replay build={build} js.bci={bci}", flush=True)
    java = [str(Path(os.environ["JAVA_HOME"], "bin", "java")), "--enable-native-access=ALL-UNNAMED",
            "--sun-misc-unsafe-memory-access=allow", "-ea", "-Dpolyglot.engine.WarnInterpreterOnly=false",
            "-Dpolyglot.js.bci=" + bci, "-Dreplay.build=" + build,
            "-cp", str(classes) + os.pathsep + classpath, "AsyncReplay"]
    samples = int(os.environ.get("REPLAY_SAMPLES", "0"))
    warmup = int(os.environ.get("REPLAY_WARMUP", "3"))
    turns = int(os.environ.get("REPLAY_TURNS", "10000"))
    check(samples >= 0 and warmup >= 0 and turns > 0, "Invalid benchmark parameters")
    for language in sys.argv[2:] or ["js", "python"]:
        check(language in ("js", "python"), f"Unknown language {language!r}")
        path = classes / (language + ".capture")
        args = [language, str(path), "3"]
        subprocess.run(java + ["record", *args], timeout=90, check=True)
        original = path.read_bytes()
        subprocess.run(java + ["mismatch", *args], timeout=90, check=True)
        debug(java + ["debug", *args], language, bci)
        check(path.read_bytes() == original, "Debugger changed the capture")
        if samples:
            args = [language, str(path.with_suffix(".long")), str(turns)]
            subprocess.run(java + ["record", *args], timeout=90, check=True)
            for mode in ("plain", "disabled", "recording", "indexed"):
                subprocess.run(java + [mode, *args, str(warmup), str(samples)], timeout=300, check=True)


if __name__ == "__main__":
    main()
