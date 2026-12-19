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
import argparse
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


# Names that show the pack's own mods in the server log (mod ids, mixin configs, log prefixes).
PACK_MOD_NAMES = ("sable", "flowing_fluids", "flowingfluids", "dynamicatmosphere", "layeredslopes",
                  "smoothslopes", "freeterraforged")


def report_loaded_mods(label, server_dir, text):
    """Prints which jars were in mods/ and, for each pack mod, whether the server log names it,
    with its first such line, so a run shows the extra mods really came up (NeoForge refuses to
    start on a missing or unsupported mandatory dependency, which run_pack_server already fails on)."""
    jars = sorted(p.name for p in (server_dir / 'mods').glob('*.jar'))
    counts = re.findall(r'Loading (\d+) mods', text)
    print(f"route[{label}] server up, jars in mods/: {', '.join(jars)}; "
          f"mod count line: {counts[-1] if counts else 'none'}", flush=True)
    lines = text.splitlines()
    for name in PACK_MOD_NAMES:
        hits = [line for line in lines if name in line.lower()]
        first = hits[0].strip()[:200] if hits else ''
        print(f"route[{label}] log mentions {name}: {len(hits)} line(s){'; first: ' + first if first else ''}",
              flush=True)


def dimension_min_y(datapack_dir):
    path = datapack_dir / 'data' / 'minecraft' / 'dimension_type' / 'overworld.json'
    return json.loads(path.read_text())['min_y']


# A natural floor below Y=-64 on the deep route that smoothing judged eligible and wrote in both
# measured fix arms (#9 and its batching follow-up, Dec 19): the deep run's positive control.
DEEP_CONTROL = (4378, -225, 71)


def verify_deep_route(on, expect_min_y):
    """The deep fixture counts only if the world really reached the floor and the route found a
    natural floor or ceiling below Y=-64. The positive control must be written whenever its chunk
    finished; if its chunk did not finish by the cutoff and nothing deep was eligible, this arm is
    inconclusive about deep coverage rather than a broken fixture, and says so."""
    final = on["final"]
    if final.get("world_min_y") != str(expect_min_y):
        raise RuntimeError(f"deep route: world_min_y {final.get('world_min_y')} is not {expect_min_y}")
    if int(final.get("deep_transitions_found", "0")) == 0:
        raise RuntimeError("deep route: no natural floor or ceiling below Y=-64 on the route; fixture not verified")
    eligible = sum(int(final.get(k, "0")) for k in (
        "deep_written", "deep_write_did_not_stick", "deep_waiting_on_neighbour", "deep_waiting_on_budget"))
    control, control_chunk = final.get("watch_outcome", "none"), final.get("watch_chunk", "not_seen")
    summary = (f"world floor {expect_min_y}, {final.get('deep_transitions_found')} natural transitions below "
               f"Y=-64 (e.g. {final.get('deep_transition_examples')}), {eligible} eligible events, "
               f"{final.get('deep_written')} natural deep writes that stuck (e.g. {final.get('deep_write_examples')}), "
               f"positive control {final.get('watch_pos')} {control} (chunk {control_chunk})")
    if control_chunk == "done" and control != "written":
        raise RuntimeError(f"deep route: the positive control's chunk finished but the control was not written; {summary}")
    if control == "written":
        print(f"deep route verified: {summary}", flush=True)
    elif eligible > 0:
        print(f"deep route verified by other eligible events; the positive control's chunk did not finish by the "
              f"cutoff; {summary}", flush=True)
    else:
        print(f"deep route inconclusive in this arm: the positive control's chunk did not finish by the cutoff "
              f"and nothing deep was eligible; {summary}", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("server_dir")
    parser.add_argument("datapack_dir")
    parser.add_argument("--prefix", default="exact")
    parser.add_argument("--expect-min-y", type=int, default=None)
    args = parser.parse_args()
    server_dir = Path(args.server_dir).resolve()
    datapack_dir = Path(args.datapack_dir).resolve()
    min_y = dimension_min_y(datapack_dir)
    print(f"{args.prefix}: preset datapack {datapack_dir.name}, overworld min_y {min_y}", flush=True)
    if args.expect_min_y is not None and min_y != args.expect_min_y:
        raise RuntimeError(f"preset datapack min_y is {min_y}, expected {args.expect_min_y}")
    workdir = Path.cwd()
    (server_dir / 'user_jvm_args.txt').write_text('-Xmx6G\n')
    base = 25582 if args.prefix == "exact" else 25682
    runs = [(f"{args.prefix}-enabled", base, base + 10, True), (f"{args.prefix}-disabled", base + 1, base + 11, False)]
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
            report_loaded_mods(label, server_dir, Path(log_path).read_text(errors='replace'))
            watch = DEEP_CONTROL if args.expect_min_y is not None and args.expect_min_y < -64 else None
            routes[label] = ftf.route_probe(rcon_port, label, smoothing, log_path=log_path, watch=watch)
        finally:
            ftf.stop_server(process, log, rcon_port)

    on, off = routes[f"{args.prefix}-enabled"], routes[f"{args.prefix}-disabled"]
    output = 'exact-route-comparison.json' if args.prefix == "exact" else f'exact-route-{args.prefix}-comparison.json'
    ftf.route_comparison(on, off, output=output)
    if int(on["final"].get("done", "0")) == 0:
        raise RuntimeError("smoothing on finished no route chunk at all; see the figures above")
    if int(off["final"].get("done", "0")) != 0 or int(off["final"].get("skipped", "0")) == 0:
        raise RuntimeError("smoothing off did not skip the route chunks; the switch did not take effect")
    if args.expect_min_y is not None and args.expect_min_y < -64:
        verify_deep_route(on, args.expect_min_y)


if __name__ == '__main__':
    main()
