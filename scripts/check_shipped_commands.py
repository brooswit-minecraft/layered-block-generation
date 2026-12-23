"""CI-only check that the shipped jar has no commands, on a real NeoForge dedicated server.

1. The shipped jar has no class that registers a command.
2. With only the shipped jar and Layered Blocks, the server starts, new terrain is generated and
   the console does not know the test commands.
3. With the test-only fixture mod added, a hold makes real underground writes in new terrain wait,
   and ending the hold lets waiting writes go through. That proves the fixture still reaches the
   shipped smoothing code, which no longer knows about it.

Usage: python3 scripts/check_shipped_commands.py <mod jar> --qa-fixture <jar> --layered-blocks <jar>
"""
import argparse
import tempfile
import time
from pathlib import Path

import neoforge_server as neoforge

TEST_COMMANDS = [f"smoothslopes debug {name}" for name in ("status", "hold all", "hold 0 0", "release")]
STATUS = r"(\d+) chunk\(s\) still smoothing .*?(\d+) underground write\(s\) waiting"
# Two areas of 8 x 8 chunks, far from spawn and from each other, so each is new when it is loaded.
FIRST_AREA = "2000 2000 2127 2127"
SECOND_AREA = "4000 4000 4127 4127"


def waiting(server):
    return int(server.run("smoothslopes debug status", STATUS).group(2))


def wait_until(server, what, done, seconds=240):
    deadline = time.monotonic() + seconds
    while True:
        count = waiting(server)
        if done(count):
            return count
        if time.monotonic() > deadline:
            raise RuntimeError(f"Not within {seconds} seconds: {what} (waiting writes: {count})")
        time.sleep(3)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mod")
    parser.add_argument("--qa-fixture", required=True)
    parser.add_argument("--layered-blocks", required=True)
    args = parser.parse_args()

    shipped = neoforge.command_classes(args.mod)
    if shipped:
        raise SystemExit(f"The shipped jar registers commands: {shipped}")
    if not neoforge.command_classes(args.qa_fixture):
        raise SystemExit("The QA fixture jar registers no command")

    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as directory:
        root = Path(directory)
        neoforge.install(root, neoforge.neo_version(Path(__file__).resolve().parent.parent),
                         {"level-seed": "1", "online-mode": "false", "max-tick-time": "-1"})

        neoforge.set_mods(root, args.mod, args.layered_blocks)
        with neoforge.Server(root) as server:
            for command in TEST_COMMANDS:
                server.run(command, neoforge.NO_SUCH_COMMAND)
            server.run(f"forceload add {FIRST_AREA}", r"[Mm]arked \d+ chunks", 120)
            server.run("forceload remove all", r"[Uu]nmarked|no longer", 120)
        print("Verified: the shipped jar starts and has no test command", flush=True)

        neoforge.set_mods(root, args.mod, args.layered_blocks, args.qa_fixture)
        with neoforge.Server(root) as server:
            server.run("smoothslopes debug hold all", r"Holding every chunk")
            server.run(f"forceload add {SECOND_AREA}", r"[Mm]arked \d+ chunks", 120)
            held = wait_until(server, "a hold makes underground writes wait", lambda count: count >= 20)
            server.run("smoothslopes debug release", r"Released the hold on every chunk")
            left = wait_until(server, "ending the hold lets writes through", lambda count: count < held // 2)
        print(f"Verified: {held} underground writes waited during the hold, {left} after it ended", flush=True)


if __name__ == "__main__":
    main()
