#!/usr/bin/env python3
"""Compares two runs of the same fixed route chunk by chunk, so a change in the completion set
can't pass for a change in speed.

Each arm is a job log (or any text) holding the route's `route[<label>] chunk-time ...` lines and
its `route[<label>] final raw: ... window_s=...` line, as exact_pack_route.py prints them.

    compare_arms.py baseline=run-a.log:deep-enabled fix=run-b.log:deep-enabled [--cutoff-s 215]

Both arms are cut at the same time from the window start (by default the shorter window), so a
chunk that finished after the cutoff counts as unfinished. Times are then reported separately for
chunks that finished in both arms (the like-for-like comparison) and for chunks that finished in
only one arm (the second arm's rescued chunks, or the first arm's), with unfinished counts for each.
"""
import argparse
import json
import math
import re
import sys
from pathlib import Path


def percentile(values, p):
    """Nearest rank, as ConversionLatency.Samples does; None when empty."""
    if not values:
        return None
    ordered = sorted(values)
    rank = math.ceil(p / 100.0 * len(ordered))
    return ordered[max(0, min(len(ordered) - 1, rank - 1))]


def read_arm(spec):
    name, rest = spec.split("=", 1)
    path, label = rest.rsplit(":", 1)
    text = Path(path).read_text(errors="replace")
    prefix = f"route[{label}] chunk-time "
    done, opened = {}, {}
    for line in text.splitlines():
        if prefix not in line:
            continue
        fields = line.split(prefix, 1)[1].split()
        if not fields or fields[0] not in ("done", "open"):
            continue
        key = (int(fields[1]), int(fields[2]))
        if fields[0] == "done":
            full_at, first, stable, done_at = fields[3:7]
            done[key] = {"full_at_ms": int(full_at), "first_layer_ms": None if first == "-" else int(first),
                         "stable_ms": int(stable), "done_at_ms": int(done_at)}
        else:
            opened[key] = {"state": fields[3], "full_at_ms": None if fields[4] == "-" else int(fields[4])}
    window = re.findall(rf"route\[{re.escape(label)}\] final raw: .*?\bwindow_s=([0-9.]+)", text)
    if not done and not opened:
        raise SystemExit(f"{name}: no chunk-time lines for {label} in {path}")
    return {"name": name, "label": label, "done": done, "open": opened,
            "window_s": float(window[-1]) if window else None}


def stats(rows, field):
    values = [r[field] for r in rows if r[field] is not None]
    return {"n": len(values), "p50_s": seconds(percentile(values, 50)), "p95_s": seconds(percentile(values, 95)),
            "max_s": seconds(percentile(values, 100))}


def seconds(ms):
    return None if ms is None else round(ms / 1000.0, 1)


def compare(a, b, cutoff_s):
    cutoff_ms = cutoff_s * 1000
    universe = set(a["done"]) | set(a["open"]) | set(b["done"]) | set(b["open"])

    def finished(arm):
        return {k for k, v in arm["done"].items() if v["done_at_ms"] <= cutoff_ms}

    fa, fb = finished(a), finished(b)
    both, only_a, only_b = fa & fb, fa - fb, fb - fa

    def unfinished(arm, done_set):
        rest = universe - done_set
        late = sum(1 for k in rest if k in arm["done"])
        started = sum(1 for k in rest if arm["open"].get(k, {}).get("state") == "started")
        waiting = sum(1 for k in rest if arm["open"].get(k, {}).get("state") == "waiting")
        unseen = len(rest) - late - started - waiting
        return {"total": len(rest), "finished_after_cutoff": late, "started": started, "waiting_to_start": waiting,
                "not_tracked": unseen}

    def timing(arm, keys):
        rows = [arm["done"][k] for k in keys]
        return {"first_layer": stats(rows, "first_layer_ms"), "stable": stats(rows, "stable_ms")}

    return {
        "cutoff_s": cutoff_s,
        "route_chunks_seen": len(universe),
        "arms": [a["name"], b["name"]],
        "finished": {a["name"]: len(fa), b["name"]: len(fb)},
        "unfinished": {a["name"]: unfinished(a, fa), b["name"]: unfinished(b, fb)},
        "finished_in_both": {"n": len(both), a["name"]: timing(a, both), b["name"]: timing(b, both)},
        f"finished_only_in_{b['name']}": {"n": len(only_b), b["name"]: timing(b, only_b)},
        f"finished_only_in_{a['name']}": {"n": len(only_a), a["name"]: timing(a, only_a)},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("first", help="name=path:label, e.g. baseline=run.log:deep-enabled")
    parser.add_argument("second", help="name=path:label, the arm whose rescued chunks are reported")
    parser.add_argument("--cutoff-s", type=float, default=None,
                        help="common cutoff from the window start; default the shorter final window")
    args = parser.parse_args()
    a, b = read_arm(args.first), read_arm(args.second)
    cutoff = args.cutoff_s
    if cutoff is None:
        windows = [w for w in (a["window_s"], b["window_s"]) if w is not None]
        if not windows:
            raise SystemExit("no final window in either log; pass --cutoff-s")
        cutoff = min(windows)
    json.dump(compare(a, b, cutoff), sys.stdout, indent=2)
    print()


if __name__ == "__main__":
    main()
