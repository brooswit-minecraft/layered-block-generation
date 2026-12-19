#!/usr/bin/env python3
"""Disposable CI only: the fixed fresh-route comparison on the exact player pack.

Boots a plain NeoForge dedicated server (installed by the workflow, mods from fetch_pack.py plus
this build's Smooth Slopes jar and FreeTerraForged 1.0.0) twice, each time in a brand-new world
with the same seed and FreeTerraForged's default preset applied as a datapack: once with
worldgenSmoothing on, once off. In each it runs the same 54-chunk route as the FreeTerraForged
acceptance job (route_probe) and then prints and saves the side-by-side comparison. Only
measures: no timing thresholds. It fails only if a server does not start, the latency command
gives no figures, or the smoothing switch visibly did nothing.

Usage: exact_pack_route.py <server-dir> <ftf-datapack-dir>
"""
import importlib.util
import json
import re
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location(
    "ftf_acceptance", HERE.parent / "freeterraforged-acceptance" / "ftf_acceptance.py")
ftf = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ftf)


def run_pack_server(server_dir, log_path, ready_deadline=600):
    log = open(log_path, 'w')
    process = subprocess.Popen(['bash', 'run.sh', 'nogui'], cwd=server_dir, stdout=log,
                               stderr=subprocess.STDOUT, start_new_session=True)
    deadline = time.monotonic() + ready_deadline
    while time.monotonic() < deadline:
        text = Path(log_path).read_text(errors='replace')
        if re.search(r'Done \(', text):
            return process, log
        if re.search(r'Failed to start the minecraft server|ModLoadingException|Missing or unsupported mandatory dependencies', text):
            raise RuntimeError(f"server failed to start, see {log_path}:\n{text[-4000:]}")
        if process.poll() is not None:
            raise RuntimeError(f"server exited before readiness, see {log_path}:\n{text[-4000:]}")
        time.sleep(2)
    raise RuntimeError(f"server startup timeout, see {log_path}")


def main():
    server_dir = Path(sys.argv[1]).resolve()
    datapack_dir = Path(sys.argv[2]).resolve()
    workdir = Path.cwd()
    (server_dir / 'user_jvm_args.txt').write_text('-Xmx6G\n')
    runs = [("exact-enabled", 25582, 25592, True), ("exact-disabled", 25583, 25593, False)]
    routes = {}
    for label, port, rcon_port, smoothing in runs:
        level_name = f"exact-route-{label}"
        if (server_dir / level_name).exists():
            raise RuntimeError(f"refusing to reuse an existing world at {server_dir / level_name}")
        ftf.write_server_properties(server_dir, port, rcon_port, level_name, smoothing)
        ftf.seed_datapack(server_dir, level_name, datapack_dir)
        log_path = workdir / f'exact-route-{label}-server.log'
        process, log = run_pack_server(server_dir, log_path)
        try:
            mods = re.findall(r'Loading (\d+) mods', Path(log_path).read_text(errors='replace'))
            print(f"route[{label}] server up, mods loaded: {mods[-1] if mods else 'unknown'}", flush=True)
            routes[label] = ftf.route_probe(rcon_port, label, smoothing)
        finally:
            ftf.stop_server(process, log, rcon_port)

    on, off = routes["exact-enabled"], routes["exact-disabled"]
    ftf.route_comparison(on, off, output='exact-route-comparison.json')
    if int(on["final"].get("done", "0")) == 0:
        raise RuntimeError("smoothing on finished no route chunk at all; see the figures above")
    if int(off["final"].get("done", "0")) != 0 or int(off["final"].get("skipped", "0")) == 0:
        raise RuntimeError("smoothing off did not skip the route chunks; the switch did not take effect")


if __name__ == '__main__':
    main()
