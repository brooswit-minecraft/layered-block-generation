"""CI-only helpers: install a clean NeoForge dedicated server and talk to its console."""
import os
import queue
import re
import shutil
import signal
import subprocess
import threading
import time
import urllib.request
import zipfile
from pathlib import Path

INSTALLER = "https://maven.neoforged.net/releases/net/neoforged/neoforge/{0}/neoforge-{0}-installer.jar"
READY = re.compile(r'Done \(.*For help, type "help"')
FORMATTING = re.compile("\u00a7.")
NO_SUCH_COMMAND = r"Unknown or incomplete command|Incorrect argument for command"
COMMAND_EVENTS = (b"net/neoforged/neoforge/event/RegisterCommandsEvent",
                  b"net/neoforged/neoforge/client/event/RegisterClientCommandsEvent")


def command_classes(jar):
    """The classes in this jar that listen for command registration."""
    with zipfile.ZipFile(jar) as archive:
        return sorted(name for name in archive.namelist() if name.endswith(".class")
                      and any(event in archive.read(name) for event in COMMAND_EVENTS))


def neo_version(repo_root):
    for line in (Path(repo_root) / "gradle.properties").read_text().splitlines():
        key, _, value = line.partition("=")
        if key.strip() == "neo_version":
            return value.strip()
    raise RuntimeError("gradle.properties has no neo_version")


def install(root, version, properties):
    """Installs the server into root with a flat, offline test world."""
    root = Path(root)
    installer = root / "installer.jar"
    with urllib.request.urlopen(INSTALLER.format(version), timeout=120) as response:
        installer.write_bytes(response.read())
    subprocess.run(["java", "-jar", installer.name, "--installServer"], cwd=root, check=True,
                   stdout=subprocess.DEVNULL, timeout=600)
    (root / "eula.txt").write_text("eula=true\n")
    (root / "user_jvm_args.txt").write_text("-Xmx2G\n")
    write_properties(root, properties)
    (root / "mods").mkdir()


def write_properties(root, properties):
    (Path(root) / "server.properties").write_text("".join(f"{key}={value}\n" for key, value in properties.items()))


def set_mods(root, *jars):
    """Makes the mods folder hold exactly these jars."""
    mods = Path(root) / "mods"
    for old in mods.glob("*.jar"):
        old.unlink()
    for jar in jars:
        shutil.copy2(jar, mods / Path(jar).name)


class Server:
    """A running server. Use as a context manager: it is stopped at the end, cleanly on success."""

    def __init__(self, root):
        self.process = subprocess.Popen(
            ["bash", "run.sh", "nogui"], cwd=root, stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, start_new_session=True,
        )
        self.lines = queue.Queue()
        self.log = []
        threading.Thread(target=self._read, daemon=True).start()

    def __enter__(self):
        try:
            self._wait(READY, 300, "reaching ready")
        except BaseException:
            self._kill()
            raise
        return self

    def __exit__(self, kind, error, trace):
        try:
            if kind is None:
                self.send("stop")
                if self.process.wait(timeout=120) != 0:
                    raise RuntimeError("Server did not shut down cleanly")
        finally:
            self._kill()

    def _read(self):
        for line in self.process.stdout:
            print(line, end="", flush=True)
            clean = FORMATTING.sub("", line)
            self.log.append(clean)
            self.lines.put(clean)
        self.lines.put(None)

    def _wait(self, pattern, timeout, what):
        deadline = time.monotonic() + timeout
        while True:
            try:
                line = self.lines.get(timeout=max(0.01, deadline - time.monotonic()))
            except queue.Empty:
                raise RuntimeError(f"Timed out after {timeout} seconds: {what}") from None
            if line is None:
                raise RuntimeError(f"Server exited: {what}")
            match = re.search(pattern, line)
            if match:
                return match

    def send(self, command):
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()

    def run(self, command, pattern, timeout=60):
        """Sends a console command and returns the first later output line matching pattern."""
        self.send(command)
        return self._wait(pattern, timeout, command)

    def test(self, condition):
        """Whether `execute <condition>` passes, such as `if block 0 0 0 minecraft:stone`."""
        return self.run(f"execute {condition}", r"Test (passed|failed)").group(1) == "passed"

    def _kill(self):
        if self.process.poll() is None:
            os.killpg(self.process.pid, signal.SIGTERM)
            try:
                self.process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                os.killpg(self.process.pid, signal.SIGKILL)
                self.process.wait()
